(ns glimmer.ratom
  "Reactive atoms for glimmer — a reagent-style reactive model, with no ties to
  any UI toolkit.

  Three reactive cell kinds, all read with @ and (for the mutable ones) written
  with reset!/swap! exactly like reagent:

    (atom x)        a mutable reactive cell
    (cursor a path) a lens into a map atom by path — writable
    (reaction f)    a read-only derived cell; f is (re)run when its deps change

  All three implement IReactiveCell, the protocol below. That is the seam that
  lets a different backend stand in for the in-memory atom — e.g. a durable atom
  that persists every mutation to a database — while @, reset!, swap!, cursors
  and reactions keep working unchanged.

  Auto-dependency tracking works exactly like reagent/mr-clean: while a component
  renders, glimmer binds *current-watcher*; any reactive cell dereffed during that
  render registers the component's re-render function as a watcher, so a
  reset!/swap! on that cell later re-runs the component.

  Implementation note: jolt's reader hardcodes @x => (clojure.core/deref x) and
  clojure.core/{deref,reset!,swap!} are host primitives bound to a single fixed
  record type. To make @/reset!/swap! work for reactive cells without per-call
  ceremony, this namespace captures the host implementations and rebinds the
  clojure.core vars to dispatching versions that intercept reactive cells and
  delegate to the host for everything else (plain atoms, futures, delays). This
  mirrors how jolt itself chains futures/promises into deref. The rebind is a
  runtime library operation, not a jolt source change."
  (:refer-clojure :exclude [atom deref reset! swap!]))

;; --- host primitives, captured before any rebind -----------------------------
;; These are the values of the clojure.core vars at this namespace's load time —
;; the fully-built host deref (atoms/futures/promises/delays/reduced) and the host
;; reset!/swap!. All host-atom mutation inside this file goes through them so the
;; rebind below can't recurse into our own dispatchers.
(def ^:private host-deref  clojure.core/deref)
(def ^:private host-reset! clojure.core/reset!)
(def ^:private host-swap!  clojure.core/swap!)

;; --- watcher tracking --------------------------------------------------------
;; Bound to a component's re-render function while that component renders; nil
;; outside a render, so plain derefs (tests, host code) pay only a nil check.
(def ^:dynamic *current-watcher* nil)

;; --- the reactive-cell protocol ---------------------------------------------
(defprotocol IReactiveCell
  "The contract every reactive cell implements so @ / reset! / swap! and
  auto-dependency tracking work on it. Implement this to swap in a different
  atom backend, e.g. a durable atom that persists each mutation to a database:

    (defrecord DurableAtom [id db state watches]
      IReactiveCell
      (-value [_] @state)                    ; current value, no watcher registration
      (-reset! [this v] ...)                 ; persist v, notify watchers on change, return v
      (-add-watch! [_ w] ...)                ; register watcher fn w
      (-remove-watch! [_ w] ...)             ; unregister watcher fn w
      (-notify-watches! [this]               ; call each watcher with this cell,
        (notify-watchers! this watches)))    ; deferring components until reactions settle

  A watcher is a fn of one argument — the cell that fired. Read-only cells
  (reactions) signal by throwing from -reset!."
  (-value [this])
  (-reset! [this new-value])
  (-add-watch! [this watcher])
  (-remove-watch! [this watcher])
  (-notify-watches! [this]))

(defprotocol IAtomicSwap
  "A cell that can apply a function to its value atomically. swap! uses it
  when a cell has it; without it, swap! reads the value and resets it, which
  loses a write when two threads swap at once."
  (-swap! [this f] "Set the value to (f value) atomically, notify watchers on
  change, and return the new value."))

;; --- built-in reactive cells -------------------------------------------------
;; Records rather than plain maps: protocol dispatch is per-type, so the three
;; cell kinds each extend IReactiveCell below. Keyword lookup (:state, :watches,
;; :src, :path, :f, :trigger) keeps working because records are maps.

;; --- glitch-free propagation -------------------------------------------------
;; A change is delivered in two phases. Marking: the changed cell's propagating
;; watchers (reaction triggers and cursor links) run at once and mark each
;; downstream reaction :dirty (a direct input changed) or :check (an input
;; reaction may have changed), computing nothing. Stabilizing: each marked
;; reaction is brought up to date, pulling its input reactions first. A reaction
;; therefore never computes from a mix of old and new inputs, and one reachable
;; along two paths (a diamond) computes once. Every other watcher, such as a
;; component re-render, is deferred until the graph is stable and called once.
;; A cell that notifies its watchers directly (a custom IReactiveCell) still
;; works: each reaction trigger opens a batch of its own when none is open.
(def ^:dynamic ^:private *batch* nil)

(defn- propagating
  "Mark watcher fn f as part of the reactive graph: it runs during marking
  rather than being deferred until the graph is stable."
  [f]
  (with-meta f {::propagates true}))

(defn- propagating? [w] (boolean (::propagates (meta w))))

(declare update-if-necessary!)

;; A batch belongs to the thread that opened it (*batch* is a binding), so its
;; collections are plain mutable ones. A reaction records the batch that marked
;; it in its own marked-in cell, which spares hashing a record per mark.
(defn- new-batch []
  {:marked (java.util.ArrayList.)
   :deferred (java.util.ArrayList.)
   :deferred-seen (java.util.IdentityHashMap.)})

(defn- deliver-watch!
  "Call watcher w with cell, or defer it to the end of the open batch."
  [w cell]
  (if (or (nil? *batch*) (propagating? w))
    (w cell)
    (let [{:keys [deferred deferred-seen]} *batch*]
      (when-not (.containsKey deferred-seen w)
        (.put deferred-seen w true)
        (.add deferred [w cell])))))

(defn- stabilize!
  "Bring every reaction marked in batch up to date. Returns the first error."
  [batch]
  (let [marked (:marked batch)]
    ;; The list can grow while it is walked: a recompute may mark a reaction.
    (loop [i 0 error nil]
      (if (< i (.size marked))
        (let [e (try (update-if-necessary! (.get marked i)) nil
                     (catch Throwable e e))]
          (recur (inc i) (or error e)))
        (do (dotimes [j (.size marked)]
              (host-reset! (:marked-in (.get marked j)) nil))
            error)))))

(defn- run-deferred!
  "Call each deferred watcher once. Returns the first error."
  [batch]
  (let [deferred (:deferred batch)]
    (when-not (.isEmpty deferred)
      (reduce (fn [error [w cell]]
                (let [e (try (w cell) nil (catch Throwable e e))]
                  (or error e)))
              nil
              (vec deferred)))))

(defn- with-batch
  "Run f inside a propagation batch, opening one when none is open. The batch
  that opens stabilizes the graph, then runs deferred watchers outside it, so a
  watcher that writes a cell starts a batch of its own. The first error from f,
  a reaction or a watcher is rethrown once everything has run."
  [f]
  (if *batch*
    (f)
    (let [batch (new-batch)
          error (binding [*batch* batch]
                  (let [e (try (f) nil (catch Throwable e e))]
                    (or e (stabilize! batch))))
          error (let [e (run-deferred! batch)] (or error e))]
      (when error (throw error))
      nil)))

(defn- notify-all! [cell watches]
  (let [ws (host-deref watches)]
    (cond
      (empty? ws) nil
      ;; Nothing downstream is a reaction or cursor, and no batch is open: there
      ;; is no graph to stabilize, so the watchers run directly.
      (and (nil? *batch*)
           (not (reduce (fn [_ w] (if (propagating? w) (reduced true) false)) false ws)))
      (doseq [w ws] (w cell))
      :else (with-batch #(doseq [w ws] (deliver-watch! w cell))))))

(defn batch
  "Run f as one propagation: reactions marked by the writes in f settle once,
  after f returns, and watchers such as component re-renders run after that.
  For a custom IReactiveCell whose single write notifies several cells. Nested
  calls join the open batch. Rethrows the first error once everything ran."
  [f]
  (with-batch f))

(defn notify-watchers!
  "Deliver a change of cell to the watcher fns held in the host atom watches.
  A custom IReactiveCell calls this from -notify-watches! so that reactions
  update glitch-free and other watchers run once the graph has settled."
  [cell watches]
  (notify-all! cell watches))

(defrecord RAtom [state watches]
  IReactiveCell
  (-value [_] (host-deref state))
  (-reset! [this v]
    (let [[old _] (reset-vals! state v)]
      (when (not= old v)
        (-notify-watches! this))
      v))
  (-add-watch! [_ w] (host-swap! watches clojure.core/conj w))
  (-remove-watch! [_ w] (host-swap! watches clojure.core/disj w))
  (-notify-watches! [this] (notify-all! this watches))
  IAtomicSwap
  (-swap! [this f]
    (let [[old new] (swap-vals! state f)]
      (when (not= old new)
        (-notify-watches! this))
      new)))

(defrecord Cursor [src path watches]
  IReactiveCell
  (-value [_] (get-in (-value src) path))
  ;; src is always a reactive cell (cursor flattens to its root), so write back
  ;; through the protocol rather than the public dispatcher.
  (-reset! [_ v] (-reset! src (assoc-in (-value src) path v)))
  (-add-watch! [_ w] (host-swap! watches clojure.core/conj w))
  (-remove-watch! [_ w] (host-swap! watches clojure.core/disj w))
  (-notify-watches! [this] (notify-all! this watches))
  IAtomicSwap
  (-swap! [_ f]
    (if (satisfies? IAtomicSwap src)
      (get-in (-swap! src #(update-in % path f)) path)
      (let [v (f (get-in (-value src) path))]
        (-reset! src (assoc-in (-value src) path v))
        v))))

(declare dispose!)

;; status is :clean (value current), :check (an input reaction may have
;; changed) or :dirty (an input changed). Reading a reaction that is not clean
;; brings it up to date first.
;;
;; That read may be on another thread than the write that marked it, so two
;; threads can run one body at once. revision counts the marks and the stored
;; results: a run that finds it moved computed from inputs that may be old, and
;; is thrown away. Changes to status, state and deps that belong together happen
;; under lock, which is never held while a body, a watcher or a cell runs.
(defrecord Reaction [f state watches trigger deps dispose-hooks auto-dispose? disposed? status marked-in
                     revision lock]
  IReactiveCell
  (-value [this]
    (when-not (identical? :clean (host-deref status))
      (with-batch #(update-if-necessary! this)))
    (host-deref state))
  (-reset! [this _] (throw (ex-info "a reaction is read-only" {:cell this})))
  (-add-watch! [_ w]
    (when-not (host-deref disposed?)
      (host-swap! watches clojure.core/conj w)))
  (-remove-watch! [this w]
    (let [[old new] (swap-vals! watches disj w)]
      (when (and auto-dispose? (contains? old w) (empty? new))
        (dispose! this))))
  (-notify-watches! [this] (notify-all! this watches)))

;; Every @ in the process comes through deref below once this namespace has
;; loaded, most of them on plain host atoms. satisfies? costs about seven times
;; an instance? check on jolt, which made every host @ eleven times slower, so a
;; host atom is recognised first and the protocol is asked only about the rest.
(defn- host-atom? [x] (instance? clojure.lang.Atom x))

(defn- reactive? [x] (and (not (host-atom? x)) (satisfies? IReactiveCell x)))
(defn- reaction? [x] (instance? Reaction x))
(defn- cursor? [x] (instance? Cursor x))

(def ^:dynamic *watch-scope*
  "Optional explicit subscription owner bound by a component renderer." nil)

(defn watch-scope [watcher]
  {:watcher watcher :cells (clojure.core/atom #{})})

(defn clear-subscriptions!
  "Immediately detach all subscriptions owned by this scope. Idempotent."
  [scope]
  (when scope
    (let [cells (host-deref (:cells scope))]
      (host-reset! (:cells scope) #{})
      (doseq [cell cells] (-remove-watch! cell (:watcher scope)))))
  nil)

(defn refresh-subscriptions!
  "Run f with a fresh cell set for scope, then detach only cells the refresh
  did not read. Existing watches stay in place during the refresh, preventing
  transient last-watcher disposal of cells that are read again."
  [scope f]
  (if-not scope
    (f)
    (let [cell-atom (:cells scope)
          previous (host-deref cell-atom)]
      (host-reset! cell-atom #{})
      (try
        (f)
        (finally
          (let [current (host-deref cell-atom)]
            (doseq [cell previous
                    :when (not (contains? current cell))]
              (-remove-watch! cell (:watcher scope)))))))))

;; Bound by `capture` to a fn of one cell, called for every reactive cell
;; dereffed. Independent of *current-watcher*: capture only observes which cells
;; were read, it subscribes nothing.
(def ^:dynamic *on-deref* nil)

(defn- track! [r]
  (when *current-watcher*
    (when (and *watch-scope* (= *current-watcher* (:watcher *watch-scope*)))
      (host-swap! (:cells *watch-scope*) clojure.core/conj r))
    (-add-watch! r *current-watcher*))
  (when *on-deref*
    (*on-deref* r)))

(defn- notify! [r]
  (-notify-watches! r))

(defn unwatch!
  "Remove watcher `w` from reactive cell `r`'s watch set. Used to tear down a
  component's subscriptions when it is unmounted, so a re-mount against a
  long-lived (defonce) cell doesn't leave the old tree's watchers behind. A
  watcher receives the cell it fired on, so it can also unsubscribe itself."
  [r w]
  (when (reactive? r)
    (-remove-watch! r w))
  nil)

(defn- dependency-capture
  [outer]
  (let [seen  (clojure.core/atom #{})
        cells (clojure.core/atom [])]
    {:cells cells
     :record (fn [r]
               (when-not (contains? (host-deref seen) r)
                 (host-swap! seen conj r)
                 (host-swap! cells conj r))
               (when outer (outer r)))}))

(defn capture
  "Run (f) and return [result cells]: f's value and the reactive cells it
  dereffed, each once, in the order first read. Watcher registration is
  untouched, so a render that is being captured still subscribes as usual.
  Captures nest: an outer capture also sees every cell an inner one does.

  This is what a cache of rendered output needs: store the cells with the
  result, and on a later hit re-read them (@ re-subscribes the current
  watcher) and compare their values with the ones the result was built from."
  [f]
  (let [{:keys [cells record]} (dependency-capture *on-deref*)
        result (binding [*on-deref* record] (f))]
    [result (host-deref cells)]))

;; --- the dispatching deref / reset! / swap! ----------------------------------
(defn deref
  "Read a reactive cell (registering a watcher if *current-watcher* is bound) or,
  for any other reference type, delegate to the host deref."
  ;; Every host arity must be forwarded: this var replaces clojure.core/deref for
  ;; the whole process, so dropping the blocking (timeout) arity breaks
  ;; (deref promise-or-future ms fallback) in code that never mentions glimmer.
  ;; A reactive cell never blocks — its value is always there — so the timeout
  ;; is simply unused for one.
  ([x]
   (if (reactive? x)
     (do (track! x) (-value x))
     (host-deref x)))
  ([x timeout-ms timeout-val]
   (if (reactive? x)
     (do (track! x) (-value x))
     (host-deref x timeout-ms timeout-val))))

(defn reset!
  "Write a value to a reactive cell, notifying watchers when the value actually
  changes. Delegates to the host reset! for non-reactive refs. Read-only cells
  (reactions) throw."
  ([x v]
   (if (reactive? x)
     (-reset! x v)
     (host-reset! x v))))

(defn swap!
  "Apply f (plus args) to the current value of a reactive cell and reset! it.
  Delegates to the host swap! for non-reactive refs."
  ;; Each arity forwards its own args. An earlier version had the 2-arity call
  ;; (swap! x f nil) and the varargs arity strip nils back out, which silently
  ;; dropped LEGITIMATE nil arguments: (swap! a assoc :k nil) became
  ;; (assoc @a :k) — an odd key/val count. Anything storing a nil through swap!
  ;; hit it; the reconciler storing a nil :key for an unkeyed child did.
  ([x f]
   (cond
     (host-atom? x) (host-swap! x f)
     (reaction? x) (throw (ex-info "a reaction is read-only" {:cell x}))
     (satisfies? IAtomicSwap x) (-swap! x f)
     (reactive? x) (reset! x (f (-value x)))
     :else (host-swap! x f)))
  ([x f & args]
   (cond
     (host-atom? x) (apply host-swap! x f args)
     (reaction? x) (throw (ex-info "a reaction is read-only" {:cell x}))
     (satisfies? IAtomicSwap x) (-swap! x #(apply f % args))
     (reactive? x) (reset! x (apply f (-value x) args))
     :else (apply host-swap! x f args))))

;; --- constructors ------------------------------------------------------------
(defn atom
  "A mutable reactive cell. Read with @, write with reset!/swap!."
  [v]
  (->RAtom (clojure.core/atom v) (clojure.core/atom #{})))

(defn- root-ratom [src] (if (cursor? src) (:src src) src))
(defn- root-path [src] (if (cursor? src) (:path src) []))

(defn cursor
  "A lens into the map atom `src` at `path`. Reads return (get-in @src path);
  reset!/swap! write back through (assoc-in). A cursor over another cursor is
  flattened onto the underlying atom with a concatenated path. `src` may be any
  IReactiveCell holding a map."
  [src path]
  (let [root (root-ratom src)
        full-path (vec (concat (root-path src) path))
        c (->Cursor root full-path (clojure.core/atom #{}))]
    ;; Link cursor -> source: when the source changes, fire the cursor's own
    ;; watchers so components that read this cursor re-render.
    (-add-watch! root (propagating (fn [_] (notify! c))))
    c))

(defn disposed?
  "True when a reaction has been disposed. Non-reactions return false."
  [r]
  (boolean (and (instance? Reaction r) (host-deref (:disposed? r)))))

(defn- drain-dispose-hooks!
  [r]
  (loop [first-error nil]
    (let [[hooks _] (swap-vals! (:dispose-hooks r) (constantly []))]
      (if (seq hooks)
        (recur (reduce (fn [error f]
                         (try
                           (f)
                           error
                           (catch Throwable e
                             (or error e))))
                       first-error hooks))
        (when first-error
          (throw first-error))))))

(defn add-on-dispose!
  "Register f to run once when reaction r is disposed. If r is already
  disposed, run f immediately."
  [r f]
  (host-swap! (:dispose-hooks r) conj f)
  (when (disposed? r)
    (drain-dispose-hooks! r))
  nil)

(defn dispose!
  "Detach a reaction from its dependencies and downstream watches, then run
  its disposal hooks once. Idempotent; the last computed value remains
  readable."
  [r]
  (when (and (instance? Reaction r)
             (compare-and-set! (:disposed? r) false true))
    (doseq [cell (host-deref (:deps r))]
      (-remove-watch! cell (host-deref (:trigger r))))
    (host-reset! (:deps r) #{})
    (host-reset! (:watches r) #{})
    (drain-dispose-hooks! r))
  nil)

;; Only called under r's lock, so a plain read and write is enough.
(defn- bump! [r]
  (let [revision (:revision r)]
    (host-reset! revision (inc (host-deref revision)))))

(defn- current-revision
  "r's revision, read under the lock so that the write behind the latest mark is
  visible too, on a CPU that reorders loads as well."
  [r]
  (locking (:lock r) (host-deref (:revision r))))

(defn- detach!
  "Stop watching cells r no longer reads. Another thread may have run the body
  again meanwhile and stored a result that reads one of them: then the watch is
  put back, and r marked in case the cell changed while it was off."
  [r cells]
  (when (seq cells)
    (let [trigger (host-deref (:trigger r))]
      (doseq [cell cells] (-remove-watch! cell trigger))
      (let [needed (locking (:lock r)
                     (bump! r)
                     (filterv (host-deref (:deps r)) cells))]
        (doseq [cell needed]
          (-add-watch! cell trigger)
          (trigger cell))))))

(defn- commit!
  "Store the outcome of a run of r's body when r is still at revision expected:
  the one the run began at, plus the marks it made itself. Returns
  {:old value :dropped cells}, or nil when the run is out of date; its cells are
  then kept as dependencies, since the run watched them, for the next stored
  result to drop."
  [r expected cells {:keys [value error]}]
  (locking (:lock r)
    (let [deps (host-deref (:deps r))]
      (if (not= expected (host-deref (:revision r)))
        (do (host-reset! (:deps r) (into deps cells))
            nil)
        (let [old (host-deref (:state r))
              retained (if error (into deps cells) (set cells))]
          (bump! r)
          (host-reset! (:deps r) retained)
          (when-not error (host-reset! (:state r) value))
          (host-reset! (:status r) (if error :dirty :clean))
          {:old old :dropped (remove retained deps)})))))

;; How many times the reaction body running on this thread has marked itself.
(def ^:dynamic ^:private *own-marks* nil)

(defn- run-body
  "Run r's body under its trigger, so every reactive it derefs registers that
  stable fn as a watcher. Returns [cells own-marks outcome], outcome {:value v}
  or {:error e}. The reads are r's own dependencies; they are not reported to an
  enclosing capture, which sees r itself when r is dereffed."
  [r]
  (let [{:keys [cells record]} (dependency-capture nil)
        own-marks (clojure.core/atom 0)
        outcome (try
                  {:value (binding [*current-watcher* (host-deref (:trigger r))
                                    *own-marks* own-marks
                                    *on-deref* record]
                            ((:f r)))}
                  (catch Throwable e {:error e}))]
    [(host-deref cells) (host-deref own-marks) outcome]))

(defn- recompute!
  "Run r's body and store its value, running it again when another thread
  changed r's inputs or stored a result meanwhile. Must run inside a batch;
  notifies r's watchers when the value changed."
  [r]
  (loop []
    (if (disposed? r)
      (host-reset! (:status r) :clean)
      (let [started (current-revision r)
            [cells own-marks outcome] (run-body r)]
        (if-let [{:keys [old dropped]} (commit! r (+ started own-marks) cells outcome)]
          (do (detach! r dropped)
              (when-let [error (:error outcome)] (throw error))
              (when (not= old (:value outcome))
                (notify! r)))
          ;; Out of date. A clean status means another thread's newer run was
          ;; stored, and there is nothing left to do.
          (when-not (identical? :clean (host-deref (:status r)))
            (recur)))))))

(defn- mark!
  "Record in the open batch that r's inputs changed (:dirty) or may have
  changed (:check), propagating :check to reactions downstream of r."
  [r level]
  (when-not (host-deref (:disposed? r))
    (let [status (:status r)
          marked (:marked *batch*)
          seen? (identical? *batch* (host-deref (:marked-in r)))
          old (locking (:lock r)
                (let [old (host-deref status)]
                  ;; Raise the status, never lower it: :clean < :check < :dirty.
                  (when (or (identical? :dirty level) (identical? :clean old))
                    (host-reset! status level))
                  (bump! r)
                  ;; A body that writes a cell it reads, or recomputes an input,
                  ;; marks itself. That run still counts, or it would repeat
                  ;; forever, but any other thread's run of the body doesn't.
                  (when (identical? *current-watcher* (host-deref (:trigger r)))
                    (host-swap! *own-marks* inc))
                  old))]
      ;; A reaction already brought up to date in this batch is queued again.
      (when (or (not seen?) (identical? :clean old))
        (.add marked r))
      (when-not seen?
        (host-reset! (:marked-in r) *batch*)
        (let [ws (host-deref (:watches r))]
          (when (pos? (count ws))
            (doseq [w ws :when (propagating? w)]
              (if-let [downstream (::reaction (meta w))]
                (mark! downstream :check)
                (w r)))))))))

(defn- update-if-necessary!
  "Bring r up to date: a :check reaction first updates its input reactions and
  recomputes only if one of them changed; a :dirty one recomputes."
  [r]
  (let [status (:status r)]
    (loop []
      (cond
        (host-deref (:disposed? r)) (host-reset! status :clean)

        (identical? :check (host-deref status))
        (let [started (current-revision r)]
          (loop [deps (seq (host-deref (:deps r)))]
            (when (and deps (identical? :check (host-deref status)))
              (let [d (first deps)]
                (when (and (reaction? d)
                           (not (identical? :clean (host-deref (:status d)))))
                  (update-if-necessary! d)))
              (recur (next deps))))
          ;; No input changed, so r is current, unless it was marked meanwhile.
          (locking (:lock r)
            (when (and (= started (host-deref (:revision r)))
                       (identical? :check (host-deref status)))
              (host-reset! status :clean)))
          (recur))

        (identical? :dirty (host-deref status)) (recompute! r))))
  nil)

(defn- trigger-for
  "The single watcher fn r registers on each of its dependencies. Being called
  means a dependency did change, so r is :dirty; mark! passes a possible change
  on by itself. The dependency's status can't tell the two apart, since another
  thread may mark it again between its change and this call."
  [r]
  (with-meta (fn [_] (with-batch #(mark! r :dirty)))
    {::propagates true ::reaction r}))

;; Public: the `reaction` macro expands to a call of it in the caller's namespace,
;; where a private var is refused (as on the JVM).
(defn make-reaction
  "A read-only derived cell whose value is (f). f is run immediately and again
  whenever a reactive cell it derefs changes. Other components can subscribe to
  a reaction just like any reactive (read it with @ during render).

  With {:auto-dispose? true}, removing the last external watcher disposes the
  reaction and detaches its dependencies. Ordinary reactions remain persistent."
  ([f] (make-reaction f {}))
  ([f {:keys [auto-dispose?]}]
   (let [r (->Reaction f (clojure.core/atom nil)
                       (clojure.core/atom #{}) (clojure.core/atom nil)
                       (clojure.core/atom #{}) (clojure.core/atom [])
                       (boolean auto-dispose?) (clojure.core/atom false)
                       (clojure.core/atom :dirty) (clojure.core/atom nil)
                       (clojure.core/atom 0) (Object.))]
     ;; One stable watcher fn per reaction, reused on every recompute so a reaction
     ;; registers exactly one watch per dependency. A fresh closure per recompute
     ;; would grow the dep watch set every change -> runaway render storm.
     (host-reset! (:trigger r) (trigger-for r))
     (try
       (with-batch #(recompute! r))
       r
       (catch Throwable error
         (dispose! r)
         (throw error))))))

(defmacro reaction
  "A read-only derived cell whose value is the (re)computed `body`. body is run
  immediately and again whenever a reactive cell it derefs during evaluation
  changes, e.g. (def sq (reaction (* @a @a))). Other components subscribe to a
  reaction by reading it with @ during render, exactly like an atom."
  [& body]
  `(make-reaction (clojure.core/fn [] ~@body)))

;; --- rebind clojure.core so @ / reset! / swap! work everywhere ---------------
;; The reader emits (clojure.core/deref x) for @, so rebinding the var is the
;; only way to make @ track reactive cells. reset!/swap! are rebund for symmetry
;; so component bodies read naturally. Each rebinding delegates to the captured
;; host fn for every non-reactive reference, so plain atoms, futures and delays
;; keep their full host behaviour.
(defonce ^:private _installed
  (do (alter-var-root #'clojure.core/deref  (fn [_] deref))
      (alter-var-root #'clojure.core/reset! (fn [_] reset!))
      (alter-var-root #'clojure.core/swap!  (fn [_] swap!))
      true))
