(ns glimmer.ratom-test
  (:require [clojure.test :refer [deftest is testing]]
            [glimmer.ratom :as r :refer [atom cursor reaction]]))

;; NOTE: requiring glimmer.ratom rebinds clojure.core/deref, reset! and swap!
;; so @, reset! and swap! work uniformly over reactive cells and plain host
;; atoms (the rebound ops delegate to the host for non-reactive values). The
;; plain atoms created below via clojure.core/atom therefore still behave.

(deftest ratom-read-and-write
  (testing "an atom reads its initial value"
    (is (= 0 @(atom 0))))
  (testing "reset! updates the value"
    (let [a (atom :a)]
      (reset! a :b)
      (is (= :b @a))))
  (testing "swap! applies a function"
    (let [a (atom 5)]
      (swap! a inc)
      (is (= 6 @a))
      (swap! a + 10 20)
      (is (= 36 @a)))))

(deftest host-atoms-still-work
  ;; host atoms must keep working through the rebound @ / reset! / swap!.
  (let [a (clojure.core/atom 1)]
    (is (= 1 @a))
    (reset! a 2)
    (is (= 2 @a))
    (swap! a * 3)
    (is (= 6 @a))))

(deftest swap-preserves-nil-args
  ;; swap! used to inject a nil in its 2-arity and strip nils back out in the
  ;; varargs arity, which silently dropped LEGITIMATE nil arguments:
  ;; (swap! a assoc :k nil) became (assoc @a :k) — an odd key/val count. The
  ;; reconciler storing a nil :key for an unkeyed child hit this on every render.
  (testing "host atom"
    (let [a (clojure.core/atom {})]
      (is (= {:k nil} (swap! a assoc :k nil)))
      (is (= {:k nil :j 1} (swap! a assoc :j 1)))))
  (testing "reactive cell"
    (let [a (atom {})]
      (swap! a assoc :k nil)
      (is (= {:k nil} @a))))
  (testing "a nil in any argument position survives"
    (let [a (clojure.core/atom [])]
      (swap! a conj nil)
      (is (= [nil] @a))
      (swap! a (fn [v x y] (conj v [x y])) nil :b)
      (is (= [nil [nil :b]] @a)))))

(deftest watcher-fires-on-change
  (let [a (atom 0)
        fired (clojure.core/atom 0)
        watch (fn [_] (swap! fired inc))]
    ;; simulate a render: while *current-watcher* is bound, deref registers it.
    (binding [r/*current-watcher* watch]
      @a)                                   ; register
    (is (zero? @fired) "no fires before a change")
    (reset! a 1)
    (is (= 1 @fired) "the watcher fires once on change")
    (reset! a 1)
    (is (= 1 @fired) "no fire when value is unchanged")))

(deftest watcher-registered-once
  (let [a (atom 0)
        fired (clojure.core/atom 0)]
    (binding [r/*current-watcher* (fn [_] (swap! fired inc))]
      @a @a @a)                             ; three reads, one watcher
    (reset! a 1)
    (is (= 1 @fired) "repeated derefs register the watcher only once")))

(deftest cursor-reads-and-writes-the-source
  (let [a (atom {:name "jolt" :count 0})
        c (cursor a [:count])]
    (is (= 0 @c))
    (reset! c 7)
    (is (= 7 @c))
    (is (= 7 (:count @a)) "writing the cursor updates the source path")
    (swap! c inc)
    (is (= 8 (:count @a)))))

(deftest cursor-propagates-to-its-watchers
  (let [a (atom {:x 1})
        c (cursor a [:x])
        fired (clojure.core/atom 0)]
    (binding [r/*current-watcher* (fn [_] (swap! fired inc))]
      @c)                                   ; register a watcher on the cursor
    (reset! a {:x 2})                       ; mutate the source directly
    (is (= 1 @fired) "a cursor watcher fires when its source changes")))

(deftest reaction-derives-and-recomputes
  (let [a (atom 2)
        ;; a reaction runs its body, tracking every reactive it derefs.
        squared (reaction (* @a @a))]
    (is (= 4 @squared))
    (reset! a 5)
    (is (= 25 @squared) "the reaction recomputes when a dependency changes")
    (reset! a 5)
    (is (= 25 @squared) "no recompute when the dependency value is unchanged")))

(deftest reaction-notifies-its-own-watchers
  (let [a (atom 1)
        doubled (reaction (* 2 @a))
        fired (clojure.core/atom 0)]
    (binding [r/*current-watcher* (fn [_] (swap! fired inc))]
      @doubled)                             ; subscribe to the reaction
    (reset! a 10)
    (is (= 1 @fired) "a reaction subscriber fires when the reaction recomputes")))

(deftest cursor-and-reaction-compose
  (let [state (atom {:todos [{:done false} {:done true} {:done false}]})
        done-count (reaction (count (filter :done (:todos @state))))]
    (is (= 1 @done-count))
    (swap! state update-in [:todos 0 :done] not)   ; mark first todo done
    (is (= 2 @done-count) "writing the source recomputes the derived reaction")))

(deftest reaction-keeps-one-watch-per-dependency
  ;; recompute! must register the SAME watcher fn on every recompute, so a reaction
  ;; holds exactly one watch on each dependency. A fresh closure per recompute grows
  ;; the dep's watch set every update (1,2,4,8...) which, in a component, becomes a
  ;; runaway render storm after a handful of keystrokes.
  (let [a (atom 0)
        _  (reaction (inc @a))]
    (dotimes [_ 6] (swap! a inc))
    (is (= 1 (count (clojure.core/deref (:watches a))))
        "a reaction must keep exactly one watch on a dependency across recomputes")))

(deftest the-blocking-deref-survives-the-rebind
  ;; the rebound deref replaces clojure.core/deref process-wide, so it has to
  ;; forward the blocking arity host code uses to await a promise or a future.
  (testing "a promise that is never delivered gives up and returns the fallback"
    (is (= :timed-out (deref (promise) 5 :timed-out))))
  (testing "a delivered promise returns its value"
    (let [p (promise)]
      (deliver p :ok)
      (is (= :ok (deref p 500 :timed-out)))))
  (testing "a reactive cell has its value already, so the timeout is unused"
    (is (= 7 (deref (atom 7) 0 :timed-out)))))

(deftest concurrent-swaps-lose-nothing
  ;; swap! used to read the value and reset! it in two steps, so two threads
  ;; swapping at once could both read the same value and one write was lost.
  (testing "ratom"
    (let [a (atom 0)
          fired (clojure.core/atom 0)
          _ (r/-add-watch! a (fn [_] (clojure.core/swap! fired inc)))
          threads (doall (for [_ (range 8)]
                           (doto (Thread. (fn [] (dotimes [_ 500] (swap! a inc)))) (.start))))]
      (doseq [t threads] (.join t))
      (is (= 4000 @a))
      (is (= 4000 @fired) "every change notifies once")))
  (testing "cursor"
    (let [a (atom {:n {:k 0}})
          c (cursor a [:n :k])
          threads (doall (for [_ (range 8)]
                           (doto (Thread. (fn [] (dotimes [_ 500] (swap! c inc)))) (.start))))]
      (doseq [t threads] (.join t))
      (is (= 4000 @c))
      (is (= {:n {:k 4000}} @a)))))

(deftest capture-reports-dereffed-cells
  (testing "each cell read, once, in first-read order"
    (let [a (atom 1) b (atom 1) c (cursor (atom {:x 2}) [:x])
          [v cells] (r/capture (fn [] (+ @a @b @a @c)))]
      (is (= 5 v))
      ;; a and b hold equal values but are different cells
      (is (= 3 (count cells)))
      (is (identical? a (first cells)))
      (is (identical? b (second cells)))))
  (testing "plain host atoms are not reported"
    (let [h (clojure.core/atom 1)
          [_ cells] (r/capture (fn [] @h))]
      (is (= [] cells))))
  (testing "nested captures: the outer one sees the inner one's cells"
    (let [a (atom 1) b (atom 2)
          inner (clojure.core/atom nil)
          [_ outer] (r/capture (fn []
                                 @a
                                 (reset! inner (second (r/capture (fn [] @b))))))]
      (is (= [b] @inner))
      (is (= [a b] outer))))
  (testing "capture leaves watcher registration alone"
    (let [a (atom 1)
          fired (clojure.core/atom 0)
          w (fn [_] (swap! fired inc))]
      (binding [r/*current-watcher* w]
        (r/capture (fn [] @a)))
      (reset! a 2)
      (is (= 1 @fired)))))


(deftest reaction-drops-stale-dynamic-dependencies
  (let [choose-a (atom true) a (atom 1) b (atom 2)
        r (r/make-reaction #(deref (if @choose-a a b)))]
    (reset! choose-a false)
    (is (= 2 @r))
    (is (empty? @(:watches a)))
    (is (= 1 (count @(:watches b))))))

(deftest auto-dispose-detaches-only-after-last-watcher
  (let [source (atom 1)
        r (r/make-reaction #(inc @source) {:auto-dispose? true})
        w1 (fn [_]) w2 (fn [_])]
    (binding [r/*current-watcher* w1] @r)
    (binding [r/*current-watcher* w2] @r)
    (r/unwatch! r w1)
    (is (= 1 (count @(:watches source))))
    (r/unwatch! r w2)
    (is (empty? @(:watches source)))))

(deftest removing-unknown-watcher-does-not-auto-dispose
  (let [source (atom 1)
        r (r/make-reaction #(inc @source) {:auto-dispose? true})]
    (r/unwatch! r (fn [_]))
    (is (= 1 (count @(:watches source))))
    (is (= 2 @r))))

(deftest failed-initial-reaction-cleans-up-dependencies
  (let [source (atom 1)]
    (is (thrown? Exception
                 (r/make-reaction #(do @source (throw (ex-info "boom" {}))))))
    (is (empty? @(:watches source)))))

(deftest failed-recompute-keeps-old-and-new-dependencies-until-retry
  (let [choose-a (atom true) a (atom 1) b (atom 2)
        fail? (clojure.core/atom false)
        r (r/make-reaction
           #(let [v (if @choose-a @a @b)]
              (if @fail? (throw (ex-info "boom" {})) v)))]
    (reset! fail? true)
    (is (thrown? Exception (reset! choose-a false)))
    (is (= 1 (count @(:watches a))))
    (is (= 1 (count @(:watches b))))
    (reset! fail? false)
    (reset! b 3)
    (is (= 3 @r))
    (is (empty? @(:watches a)))
    (is (= 1 (count @(:watches b))))))


(deftest explicit-dispose-runs-hooks-once-and-keeps-last-value
  (let [source (atom 1) r (r/make-reaction #(inc @source))
        seen (clojure.core/atom [])]
    (r/add-on-dispose! r #(swap! seen conj :first))
    (r/add-on-dispose! r #(swap! seen conj :second))
    (r/dispose! r)
    (r/dispose! r)
    (is (= [:first :second] @seen))
    (is (r/disposed? r))
    (is (empty? @(:watches source)))
    (reset! source 5)
    (is (= 2 @r))))

(deftest disposed-auto-reaction-reports-its-state
  (let [source (atom 1)
        r (r/make-reaction #(inc @source) {:auto-dispose? true})
        w (fn [_])]
    (binding [r/*current-watcher* w] @r)
    (r/unwatch! r w)
    (is (r/disposed? r))
    (is (= 2 @r))))

(deftest diamond-reaction-computes-once-from-consistent-inputs
  ;; x and y both derive from n; sum reads both. A change to n must not run sum
  ;; with a new x and an old y.
  (let [n (atom 1)
        x (reaction @n)
        y (reaction (* 10 @n))
        seen (clojure.core/atom [])
        sum (reaction (let [a @x b @y]
                        (swap! seen conj [a b])
                        (+ a b)))]
    (reset! seen [])
    (reset! n 2)
    (is (= [[2 20]] @seen) "sum recomputes once, never from [2 10]")
    (is (= 22 @sum))))

(deftest diamond-reaction-never-sees-a-broken-invariant
  (let [db (atom {:items [1 2 3] :idx 2})
        items (reaction (:items @db))
        idx (reaction (:idx @db))
        current (reaction (nth @items @idx))]
    (is (= 3 @current))
    (reset! db {:items [9] :idx 0})
    (is (= 9 @current))))

(deftest watchers-run-once-after-the-graph-is-stable
  (let [n (atom 1)
        x (reaction @n)
        y (reaction (* 10 @n))
        sum (reaction (+ @x @y))
        seen (clojure.core/atom [])
        w (fn [_] (swap! seen conj [@x @y @sum]))]
    (binding [r/*current-watcher* w] @x @y @sum)
    (reset! n 2)
    (is (= [[2 20 22]] @seen)
        "a watcher on several cells of one change runs once, seeing settled values")))

(deftest unchanged-intermediate-reaction-skips-downstream-work
  (let [n (atom 1)
        runs (clojure.core/atom 0)
        parity (reaction (mod @n 2))
        label (reaction (swap! runs inc) (str @parity))
        fired (clojure.core/atom 0)]
    (binding [r/*current-watcher* (fn [_] (swap! fired inc))] @label)
    (reset! n 3)
    (is (= 1 @runs))
    (is (zero? @fired))
    (reset! n 4)
    (is (= 2 @runs))
    (is (= 1 @fired))
    (is (= "0" @label))))

(deftest failed-reaction-retries-on-next-read
  (let [n (atom 1)
        fail? (clojure.core/atom false)
        r (reaction (if @fail? (throw (ex-info "boom" {})) @n))]
    (reset! fail? true)
    (is (thrown? Exception (reset! n 2)))
    (reset! fail? false)
    (is (= 2 @r) "a reaction left dirty by a failure recomputes when read")))

(deftest a-watcher-that-writes-starts-its-own-propagation
  (let [a (atom 1)
        b (atom 0)
        doubled (reaction (* 2 @b))]
    (binding [r/*current-watcher* (fn [_] (reset! b @a))] @a)
    (reset! a 5)
    (is (= 10 @doubled))))


(deftest dispose-runs-all-hooks-and-rethrows-first-error
  (let [r (r/make-reaction (constantly 1))
        seen (clojure.core/atom [])
        first-error (ex-info "first disposal failure" {:hook 1})
        second-error (ex-info "second disposal failure" {:hook 2})]
    (r/add-on-dispose! r (fn []
                           (swap! seen conj :first)
                           (throw first-error)))
    (r/add-on-dispose! r (fn []
                           (swap! seen conj :second)
                           (throw second-error)))
    (r/add-on-dispose! r #(swap! seen conj :third))
    (let [error (try (r/dispose! r) nil (catch Throwable e e))]
      (is (identical? first-error error)))
    (is (= [:first :second :third] @seen))
    (r/dispose! r)
    (is (= [:first :second :third] @seen))))

(deftest dispose-drains-hooks-registered-during-disposal
  (let [r (r/make-reaction (constantly 1))
        seen (clojure.core/atom [])]
    (r/add-on-dispose!
     r
     (fn []
       (swap! seen conj :outer)
       (r/add-on-dispose! r #(swap! seen conj :inner))))
    (r/add-on-dispose! r #(swap! seen conj :after))
    (r/dispose! r)
    (is (= #{:outer :inner :after} (set @seen)))
    (is (= 3 (count @seen)))))

;; --- reactions read on one thread while another writes ------------------------

(deftest a-slow-reader-does-not-overwrite-a-newer-value
  (let [marked (promise)
        reading (promise)
        release (promise)
        parked? (clojure.core/atom false)
        a (atom 0)
        doubled (reaction
                  (let [v @a]
                    ;; hold the reader here, after it has read a = 1
                    (when (and (= v 1) (compare-and-set! parked? false true))
                      (deliver reading true)
                      (deref release 5000 nil))
                    (* 2 v)))
        reader (future (deref marked 5000 nil) @doubled)]
    (r/batch (fn []
               (reset! a 1)
               (deliver marked true)
               (is (true? (deref reading 5000 :timeout)))))
    (reset! a 2)
    (is (= 4 @doubled) "the writer does not wait for the reader")
    (deliver release true)
    (is (= 4 (deref reader 5000 :timeout)))
    (is (= 4 @doubled))))

(deftest a-body-that-writes-its-own-input-still-settles
  (let [a (atom 0)
        r (reaction (let [v @a] (when (< v 3) (reset! a 3)) v))]
    (is (= 0 @r))
    (reset! a 5)
    (is (= 5 @r))))

(deftest reactions-settle-on-the-last-write-under-concurrent-reads
  ;; A chain, a diamond and a dependency that comes and goes, with two writers
  ;; and two readers. Whatever the interleaving, the end state must be current.
  (dotimes [_ 100]
    (let [a (atom 0)
          b (atom 0)
          x (reaction (let [v @a] (reduce + (range 10)) (* 2 v)))
          y (reaction (if (even? @a) (+ 1 @b) -1))
          z (reaction [@x @y])
          done? (volatile! false)
          readers (doall (for [cell [x z]]
                           (future (while (not @done?) @cell))))
          writers (doall (for [cell [a b]]
                           (future (dotimes [_ 50] (swap! cell inc)))))]
      (run! deref writers)
      (vreset! done? true)
      (run! deref readers)
      (is (= [100 51] @z))
      (swap! b inc)
      (is (= [100 52] @z) "still subscribed to the conditional input"))))

(deftest a-change-is-not-mistaken-for-a-possible-change
  ;; x has stored a new value, and before it notifies, another thread marks it
  ;; again. z must still take the notification as a change: x's next run gives
  ;; the same value and notifies nobody.
  (let [a (atom 1)
        x (reaction (* 2 @a))
        z (reaction [@x])]
    (reset! (:state x) 7)
    (reset! (:status x) :check)
    (r/notify-watchers! x (:watches x))
    (is (= [7] @z))))

(deftest an-input-recomputed-inside-a-body-reaches-other-runs-of-it
  ;; Two threads run z's body. One has read the old x and is held there. The
  ;; other finds x marked, recomputes it from inside z's body, and lets the first
  ;; finish. The first run is out of date and must not be stored as current.
  (let [source (clojure.core/atom 1)
        c (atom 0)
        role (clojure.core/atom {})
        read-old (promise)
        release (promise)
        slow-done (promise)
        x (reaction @source)
        z (reaction
            (let [_ @c
                  v @x]
              (case (get @role (Thread/currentThread))
                :slow (when-not (realized? read-old)
                        (deliver read-old true)
                        (deref release 5000 nil))
                :fast (when-not (realized? release)
                        (deliver release true)
                        (deref slow-done 5000 nil))
                nil)
              v))
        marked (promise)
        slow (future (deref marked 5000 nil)
                     (swap! role assoc (Thread/currentThread) :slow)
                     @z
                     (deliver slow-done true))]
    (r/batch
      (fn []
        (reset! c 1)
        (deliver marked true)
        (is (true? (deref read-old 5000 :timeout)))
        (reset! source 2)
        (reset! (:status x) :dirty)        ; marked, but z not told yet
        (swap! role assoc (Thread/currentThread) :fast)
        @z))
    (deref slow 5000 nil)
    (is (= 2 @x))
    (is (= 2 @z))))
