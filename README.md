# glimmer

A reactive GUI toolkit for [jolt](https://github.com/jolt-lang/jolt). You write
reagent-style components that return hiccup; glimmer renders them to native
widgets and keeps the widget tree in sync as reactive state changes.

This project is the portable half: reactive cells, the component model and the
reconciler. It has no dependencies and knows nothing about any toolkit. The
widgets themselves come from a backend:

- [glimmer-gtk](https://github.com/jolt-lang/glimmer-gtk) — GTK4
- [glimmer-tui](https://github.com/jolt-lang/glimmer-tui) — the terminal, over ncursesw

```clojure
(ns myapp
  (:require [glimmer.ratom :as r :refer [atom]]
            [glimmer.core :as ui]
            [glimmer-gtk.core]))            ; installs the GTK4 backend

(defn counter []
  (let [count (atom 0)]
    (fn []
      [:vbox {:spacing 12}
       [:label {:label (str "Count: " @count)}]
       [:hbox {:spacing 8}
        [:button {:label "- 1" :on-click #(swap! count dec)}]
        [:button {:label "+ 1" :on-click #(swap! count inc)}]
        [:button {:label "reset" :on-click #(reset! count 0)}]]])))

(defn -main [& _]
  (ui/run counter :title "counter" :width 320 :height 160))
```

The outer `let` runs once (so `count` persists); the inner `fn` re-runs whenever
`@count` changes, and glimmer patches the live widgets in place instead of
rebuilding them. Only the backend require names a toolkit — swapping GTK for
another backend leaves the rest of that file alone. Sizes are the one thing
that read differently: numeric props such as `:spacing`, `:margin` and
`:width-request` are in the backend's own unit, pixels (points on macOS) for
the desktop toolkits and character cells for glimmer-tui, so `{:spacing 12}`
that looks right in a GTK window is twelve blank lines in a terminal.

## Running

```sh
jolt test      # the whole suite, headless: no toolkit and no display needed
```

glimmer needs jolt 0.8.22 or newer. Earlier releases give every atom the same
hash, and the reconciler keeps maps keyed by its instance atoms, whose lookups
would then grow with the number of children.

## Components

Two shapes, exactly like reagent:

- **Form-1** — a function returning hiccup. Re-invoked when its parent passes it
  different args, or when a cell it read changes.
- **Form-2** — a function returning a render fn. The outer fn runs once on mount
  (so local atoms persist); the returned fn renders. Use this for component-local
  state.

Components are invoked as `[my-component arg ...]`. They produce no widget of
their own — they expand to native elements — but each one is its own reactive
unit: a cell it reads during render re-runs *only that component*.

As in reagent, a parent's re-render skips a child component whose fn and args
are `=` to those of its last completed render: its output depends only on its
args and the cells it reads, and a change to one of those cells re-renders it on
its own. So a component must not read state that isn't a reactive cell (a plain
`clojure.core/atom`) and expect to see it change. A native element whose hiccup
is `=` to its last render is skipped the same way, so an unchanged subtree costs
no backend calls.

A component's subscriptions are exactly the cells its latest render read: a cell
it stops reading is dropped, and unmounting or replacing it detaches them at
once rather than on each cell's next change. A `mount` that fails part-way is
unwound: the subtree created so far is disposed and its subscriptions detached
before the error propagates. A re-render that throws is not unwound: the cells
it read before throwing stay subscribed, so the next change to one of them
retries the render. A different component fn at the same slot reuses the
expanded subtree in place and discards only the previous Form-2 render fn. A
component that renders `nil` removes whatever it rendered before.

## Reactive state

All in `glimmer.ratom`, all read with `@`:

- **`(atom x)`** — a mutable reactive cell. Read with `@`, write with `reset!`/`swap!`.
- **`(cursor src path)`** — a writable lens into the map atom `src` at `path`.
  Reads return `(get-in @src path)`; writes go back through `assoc-in`.
- **`(reaction expr)`** — a read-only derived cell. `expr` runs immediately and
  again whenever a reactive cell it derefs changes. Other components subscribe
  by reading it with `@` during render. A change reaches reactions glitch-free:
  each one updates after its inputs, once per change, and watchers such as
  component re-renders run after every reaction has settled.

```clojure
(let [state   (atom {:count 0 :name "x"})
      count   (cursor state [:count])
      label   (reaction (str "count is " @count))]
  @label)   ; => "count is 0"
```

### Capturing dependencies

`(r/capture f)` runs `f` and returns `[result cells]`: the value and every
reactive cell `f` dereffed, once each, in the order first read. It only
observes: watcher registration goes on as usual, and captures nest, so an outer
capture also sees the cells an inner one read. A cache of rendered output uses
it to store a result alongside the cells it was built from; on a later hit it
re-reads those cells (which re-subscribes the current watcher) and checks their
values are still the ones the result came from.

```clojure
(let [a (atom 1) b (atom 2)]
  (r/capture #(+ @a @b)))   ; => [3 [a b]]
```

### Tables: derived state that follows the change

A reaction over a collection recomputes from scratch, so with a thousand rows
one changed row costs a thousand. `glimmer.table` has keyed collections whose
derived cells do the work of the change instead, after DBSP (Budiu et al.,
*Automatic Incremental View Maintenance for Rich Query Languages*): a map or
filter only looks at the rows that changed, and an aggregate with an inverse
(a count, a sum) takes the old row out and puts the new one in.

```clojure
(require '[glimmer.table :as t])

(def todos (t/table {1 {:title "a" :done false}}))
(def open (t/view todos (fn [_ v] (when-not (:done v) v))))     ; rows, nil drops
(def open-count (t/aggregate open t/count-of))
(def by-done (t/aggregate todos t/count-of (fn [_ v] (:done v)))) ; {false 1}

(t/put! todos 2 {:title "b" :done true})   ; costs one row, not the table
(t/delete! todos 1)
@open-count   ; => 0
```

All of them are reactive cells, read with `@`. Views and grouped aggregates are
tables to further views and aggregates. An aggregate is
`{:init x :add (fn [acc row]) :sub (fn [acc row])}`, where `sub` undoes `add`;
`count-of` and `(sum-of f)` are provided. Something without an inverse, a max
or a sort, belongs in a reaction. `swap!` and `reset!` on a table work too, but
find what changed by comparing every row. Derived cells stay registered on
their source, so `def` them rather than making them per render.

### Swapping in a backend

`atom`, `cursor` and `reaction` all implement `glimmer.ratom/IReactiveCell`, the
protocol that `@`, `reset!`, `swap!` and dependency tracking dispatch through.
Implement it to back the reactive atom with something else — for example a
durable atom that persists every mutation to a database:

```clojure
(require '[glimmer.ratom :as r :refer [atom]])

(defrecord DurableAtom [id db state watches]
  r/IReactiveCell
  (-value [_] @state)
  (-reset! [this v]
    (let [old @state]
      (when (not= old v)
        (reset! state v)
        (swap! db assoc id v)          ; persist here
        (r/-notify-watches! this))
      v))
  (-add-watch! [_ w] (swap! watches conj w))
  (-remove-watch! [_ w] (swap! watches disj w))
  (-notify-watches! [this] (r/notify-watchers! this watches)))
```

A backend cell is a drop-in replacement: `@`, `reset!`, `swap!`, `cursor` and
`reaction` all work on it unchanged.

The protocol contract is small: `-value` reads the current value without
registering a watcher; `-reset!` writes the value, notifies watchers only when
it changes, and returns it; `-add-watch!`/`-remove-watch!` manage watcher fns
(each receives the firing cell); `-notify-watches!` fires them. Read-only cells
(reactions) signal by throwing from `-reset!`. To keep reactions glitch-free, a
custom cell should implement `-notify-watches!` as
`(r/notify-watchers! this watches)`, and wrap a write that notifies several
cells in `(r/batch f)`. A cell that calls its watchers directly still works,
but each reaction watching it settles on its own, so a reaction reading two
cells changed by one write can compute from a mix of old and new values.

## re-frame events and subscriptions

The optional `glimmer.re-frame` namespace provides re-frame's unidirectional
state flow on top of the same reactive cells. Require it only in applications
that use this layer:

```clojure
(ns myapp
  (:require [glimmer.core :as ui]
            [glimmer.re-frame :as rf]
            [glimmer-gtk.core]))

(rf/reg-event-db :initialize (fn [_ _] {:count 0}))
(rf/reg-event-db :inc (fn [db _] (update db :count inc)))
(rf/reg-sub :count (fn [db _] (:count db)))

(defn counter []
  [:vbox {:spacing 12}
   [:label {:label (str "Count: " @(rf/subscribe [:count]))}]
   [:button {:label "+ 1" :on-click #(rf/dispatch [:inc])}]])

(defn -main [& _]
  (rf/dispatch-sync [:initialize])
  (ui/run counter :title "counter" :width 320 :height 160))
```

`dispatch` queues events FIFO. A scheduled turn handles the events present at
the start of that turn; events dispatched by their handlers wait for the next
turn, yielding to the UI loop between batches. With no backend scheduler, as in
headless tests, the queue drains inline, and an event dispatched inside a
handler still runs only after that handler has finished. `dispatch-sync` handles immediately and
is useful for initialization and tests, but cannot run inside another handler.

Event handlers come in three forms: `reg-event-db` takes `(db event)` and returns
a new db, `reg-event-fx` takes `(coeffects event)` and returns effects, and
`reg-event-ctx` transforms the whole interceptor context. Built-in effects are
`:db`, `:dispatch`, `:dispatch-n`, and `:fx`; the `:db` effect runs before all
other effects. Register application effects with `reg-fx` and inject coeffects
with `reg-cofx` plus `inject-cofx`.

Subscriptions are Glimmer reactions. Equal live query vectors share one cached
reaction, and a derived result that stays equal does not notify downstream
consumers. `reg-sub` supports the familiar input forms:

```clojure
(rf/reg-sub :count (fn [db _] (:count db)))
(rf/reg-sub :doubled :<- [:count] :-> #(* 2 %))
(rf/reg-sub :scaled :<- [:count] :=> (fn [count factor]
                                       (* count factor)))

@(rf/subscribe [:scaled 3]) ; => 3 when count is 1
```

An input function may return one signal, a sequential collection, or a map.
It is called as `(f query-v dynamic-v)`, as in re-frame, with `dynamic-v`
always nil; a one-argument `(fn [[_ id]] ...)` written for ClojureScript also
works. Multiple `:<-` inputs arrive as a vector, `:->` drops the query
argument, and `:=>` spreads query parameters after the input value.

Updates are glitch-free. When app-db changes, every affected subscription is
brought up to date with its inputs updated first, so a query that combines two
inputs derived from the same db never computes from one new value and one old
one, and computes once per change. Components re-render only after the whole
graph has settled.

A component owns its subscription lifetime: mounting derefs the query and
unmounting removes its watch. Removing the last consumer disposes the query,
recursively detaches upstream subscriptions, and evicts their cache entries. A
subscription held outside a component has no such owner and stays cached until
`clear-subscription-cache!`. Call that function after replacing subscription
handlers during hot reload; `clear-sub` changes registrations without clearing
live values.

## Hiccup

Elements are `[:tag props? & children]`. `props` is an optional map; children may
be native elements, component invocations (`[my-component arg]`), strings, or
numbers (rendered as labels). `nil` children are skipped and seqs are spliced, so
`(when cond [...])` leaves no hole and `(for [t tasks] [row t])` renders one
widget per task.

Which tags and props exist is the backend's vocabulary — see
[glimmer-gtk](https://github.com/jolt-lang/glimmer-gtk) for the GTK4 set
(`:vbox`, `:label`, `:button`, `:on-click`, …).

`:key` is the one prop the core reads itself: it makes a child's identity stable
across renders. See below.

## Reconciliation

Children are matched **positionally** by default: at each position the existing
widget is reused when the tag matches (props re-applied) and replaced when it
doesn't; surplus children are removed and new ones appended.

When every child in a list carries a `:key`, they are matched by **key** instead.
A row's widget, its signal handlers and its component-local state then follow the
item across insertions, removals and reorders, so a handler may safely close over
per-item state:

```clojure
(into [:vbox {}]
      (for [{:keys [id text]} @items]
        [task-row {:key id} id text]))
```

A key may be given in the props map (`[:label {:key id}]`) or as metadata
(`^{:key id} [:label ...]`), on native elements and component invocations alike.

A list can mix keyed and unkeyed children, the way a Datastar morph mixes
elements with ids and without: keyed children follow their keys, and each
unkeyed child matches the unkeyed child of the same kind (tag, or component fn)
in the same order among them. A header and footer around a keyed list keep their
widgets while the rows move. Keys that repeat within one list fall back to
positional matching.

A key also works on a component's single result. When a component returns
`^{:key id} [child id]` and the key changes, the old child is torn down and a
fresh one mounted: a Form-2 child's outer fn runs again, and component-local
state below it starts over. With the key unchanged, the child keeps its instance.

## Event handlers

Props named `:on-*` whose value is a function are event handlers. A backend
connects a handler once, when it creates the widget, so glimmer hands it a
stable function per widget and event that calls the handler the *latest* render
gave. A handler may close over plain values, and a handler that changes between
renders takes effect without the widget being recreated; one a render drops does
nothing until a render gives it again. A handler that first appears after the
widget was created is not connected by backends that wire events only at
creation, so give the key a handler from the first render.

A widget a child gains after its siblings have theirs, such as a component that
rendered nil and now renders an element, or a keyed row created ahead of the
others, is moved to where its slot sits among them rather than left at the end.
A keyed reorder moves only the rows that left their relative order, so one row
moved through a list of a thousand costs one move. Both use the backend's
optional `:reorder-child!`; a backend without it keeps the appended order.

## Backends

A backend is a plain map of functions installed with `glimmer.backend/register!`.
It says what a widget is and how to make, patch and arrange one; the core does
the rest. The full contract is in the `glimmer.backend` namespace docstring:

```clojure
{:name           :gtk4
 :create!        (fn [tag props] widget)          ; construct, apply props, wire events
 :apply-props!   (fn [tag widget props])          ; re-apply on re-render
 :append-child!  (fn [parent-tag parent child])
 :remove-child!  (fn [parent-tag parent child])
 :replace-child! (fn [parent-tag parent old new])
 ;; optional
 :patch-props!   (fn [tag widget old new])        ; re-apply knowing the last props
 :reorder-child! (fn [parent-tag parent child sibling])
 :schedule       (fn [work])                      ; run a thunk on the UI thread
 :run            (fn [opts mount-root!])          ; the event loop, backing ui/run
 :run-lifecycle  (fn [opts lifecycle])            ; own the root's lifetime instead; see below
 :dispose!       (fn [widget])                    ; release a widget that could not be attached
 :text->element  (fn [s] hiccup)}                 ; default [:label {:label s}]
```

A `widget` is whatever the backend wants — a native pointer, a record, a map. The
core never inspects one, it only hands it back.

`:patch-props!`, when present, replaces `:apply-props!` on re-render and also
receives the props the previous render applied, so a backend can set only what
changed. For a value the user edits (an entry's text, a checkbox), compare the
new prop with the old *prop*, not with the widget's live value: then a re-render
that repeats the old value leaves the user's input alone, and only a real change
from the app overwrites it.

Three implementations exist to work from: `glimmer-gtk.core` (over GTK4),
`glimmer-tui.core` (over ncursesw, which also has to supply focus and an input
loop), and `glimmer.mock-backend` in this project's tests (an in-memory tree,
which is how the reconciler is tested without a display).

Threading: a toolkit that rejects widget mutation off its main thread sets
`glimmer.backend/loop-running?` while its loop runs and supplies `:schedule`. The
core then defers re-renders onto the UI thread — that is what lets an nREPL eval
on a worker thread mutate a ratom and repaint safely. With no loop running,
renders stay synchronous, which is what makes the tests deterministic.

Lifecycle: with `:run` the core mounts the root into the container the backend
hands it and detaches the root's subscriptions when the loop returns. A backend
that owns native resources implements `:run-lifecycle` instead. It receives the
options and a map of `:mount!` (called with the container and its tag),
`:unmount!` and `:abandon!` thunks, and calls `:unmount!` on its UI thread
before destroying the container, or `:abandon!` when the native side is already
gone and only the subscriptions remain. Roots a backend mounts itself with
`glimmer.core/mount` get the same two operations as `unmount!` and `abandon!`.
`:dispose!` receives a widget the core created but could not attach.

## Architecture

The rendering core has three namespaces:

- **`glimmer.ratom`** — reactive cells and auto-dependency tracking, behind the
  `IReactiveCell` protocol (so backends can be swapped in). While a component
  renders, its re-render fn is bound as the current watcher; any cell read with
  `@` during that render subscribes the component to the cell.
- **`glimmer.backend`** — the seam described above: the registry plus the
  dispatch functions the reconciler calls.
- **`glimmer.core`** — the component model, the reconciler (positional and
  keyed), mount/unmount/abandon, and `run`/`reload!` on top of the backend's
  loop or lifecycle seam.

The reactive model is a port of the one in
[mr-clean](https://github.com/clojure-ic/mr-clean).

The opt-in event layer adds `glimmer.re-frame` as its public facade, with
`glimmer.re-frame.db`, `.interceptor`, `.events`, and `.subs` providing the
reactive app db, interceptor engine, FIFO event router/effects, and cached
subscription graph. Its event and subscription mechanics are adapted from
[re-frame](https://github.com/day8/re-frame), using Glimmer reactions and the
backend scheduler rather than another reactive or rendering runtime.

## Live development

While an app runs you can mutate a `defonce` reactive cell from the REPL and the
UI repaints. After redefining components, `(glimmer.core/reload!)` re-mounts the
root in the same window; pass a fn to swap the root component itself. State kept
in top-level `defonce` cells survives a reload — state in a component's own `let`
does not. A reload queued before the app exits does not touch a later run.

## Status

Early. The reactive core (`atom`/`cursor`/`reaction`), the component model,
the reconciler (positional, keyed, mount/unmount, subscription teardown), and
the opt-in re-frame event/subscription layer are covered by the headless test
suite; the GTK pipeline is exercised by the smoke tests in glimmer-gtk.

## Releasing

`CHANGELOG.md` lists changes under `## [Unreleased]` as they merge. To cut a
release:

1. In a PR, move those entries under a new `## [X.Y.Z] - YYYY-MM-DD` heading,
   leave `## [Unreleased]` empty above it, and merge.
2. Tag the merge commit on main and push the tag:
   `git tag -a vX.Y.Z -m vX.Y.Z <sha> && git push origin vX.Y.Z`.

The tag runs `.github/workflows/release.yml`: the tests run against the tagged
commit, the tag is checked to be on main, and a GitHub release is published
with that version's changelog section as its notes. A tag that fails makes no
release. Fix forward and tag the next version.

## License

MIT (see `LICENSE`).
