# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).
Dates are those of each tagged commit.

## [Unreleased]

## [0.2.5] - 2026-12-24

The v0.2.4 tag has the same code but no GitHub release.

### Fixed

- A reaction read on one thread while another writes its source no longer ends
  up on the older value. A run of the body whose inputs changed underneath it is
  thrown away and run again.

## [0.2.3] - 2026-12-14

### Added

- `glimmer.re-frame`: re-frame's events, effects, coeffects, interceptors and
  cached subscriptions on Glimmer reactions, with FIFO dispatch through the
  backend scheduler. Adapted from re-frame (MIT). (#27)
- Reactions can auto-dispose when their last watcher goes (`make-reaction`
  with `{:auto-dispose? true}`), with `dispose!`, `disposed?` and
  `add-on-dispose!`. (#27)
- `glimmer.ratom/batch` and `notify-watchers!`, for custom cells that want
  glitch-free propagation. (#27)

### Changed

- Reactions update glitch-free. A change marks the reactions downstream of it,
  then each one recomputes after its inputs, once per change, so a reaction
  never computes from a mix of old and new values. Watchers such as component
  re-renders run after the graph has settled. A reaction no longer reports the
  cells its body reads to an enclosing `capture`. (#27)
- A component re-render keeps the watches of cells it reads again, instead of
  dropping them all first, so a subscription it still uses is not disposed in
  between. (#27)
- A `reg-event-db` or `reg-event-fx` handler registered without interceptors
  runs without the interceptor chain, about twice as fast, with the same
  coeffects, effect order and error data. Handlers with interceptors,
  `reg-event-ctx`, a replaced `:db` coeffect and `handle` keep the chain. (#28)
- Multiple subscription inputs arrive as a vector, from an input fn or `:<-`
  pairs, and `:<-` inputs are subscribed when the subscription is built. (#28)

### Fixed

- `dispose!` runs every disposal hook, including hooks registered while it
  runs, before rethrowing the first error. `clear-subscription-cache!`
  likewise disposes every subscription past a failing hook. (#28)

## [0.2.2] - 2026-12-11

### Fixed

- A component whose whole result is a keyed component now remounts that
  child when its key changes, as reagent does. Before, a keyed Form-2 child
  kept its cached render fn and the values its outer fn captured. The check
  that skips an unchanged component also compares keys now, so a change to
  the key alone isn't skipped. (#21)

## [0.2.1] - 2026-11-23

### Fixed

- Hiccup whose `^{:key}` metadata changed is no longer skipped as unchanged. (#20)

## [0.2.0] - 2026-11-23

### Added

- `glimmer.backend/changed-props`, for backends that implement `:patch-props!`.

### Changed

- Reconciling works like a morph: a list can mix keyed and unkeyed children,
  unchanged subtrees are skipped, backends get the old props, and event
  handlers always call the latest render's handler.

## [0.1.8] - 2026-11-12

- README: size props are in the backend's unit.
- A test that swapping one component for another keeps the new children's
  order. (#17)

## [0.1.7] - 2026-10-17

### Added

- An explicit root lifecycle for backends: `:run-lifecycle` with `:mount!`,
  `:unmount!` and `:abandon!` callbacks, `:dispose!` for a widget the core
  created but couldn't attach, and `glimmer.core/abandon!`. `mount!` returns
  the mounted root, as `mount-root!` did.

### Changed

- Late widgets are placed in slot order, and a keyed reorder moves only the
  rows that were displaced. Needs Jolt 0.8.22.

### Fixed

- Component subscriptions are detached eagerly, and a failed render unwinds.
- A slot that turns from an element back into a component.

## [0.1.6] - 2026-10-14

### Added

- Tables whose views and aggregates follow each change.

## [0.1.5] - 2026-10-14

### Added

- Capture of the cells a computation reads.

### Fixed

- Host atoms are recognised before the protocol is asked.

## [0.1.4] - 2026-10-01

### Fixed

- `swap!` on a ratom is atomic. (#9)

## [0.1.3] - 2026-09-23

### Changed

- `make-reaction` is public. (#8)

## [0.1.2] - 2026-09-22

### Changed

- Relicensed under MIT.

### Fixed

- `deref` on a ratom keeps the blocking (timeout) arity. (#7)

## [0.1.1] - 2026-09-07

### Added

- The `IReactiveCell` protocol, for swappable ratom backends. (#4)

### Fixed

- `reconcile-native!` disposes the old subtree before replacing its widget. (#5)

## [0.1.0] - 2026-08-13

### Changed

- The GTK backend moved out into glimmer-gtk.

### Added

- `:scroll-top` on `:scrolled`.

### Fixed

- `swap!` dropped legitimate nil arguments. (#3)

## [0.0.5] - 2026-07-29

- deps.edn tasks run `jolt`, not `joltc`.

## [0.0.4] - 2026-07-29

### Fixed

- The widget layer declares the suppressing setters its spec closures call.

## [0.0.3] - 2026-07-23

### Added

- The app boots on the main thread without blocking the REPL.
- `reload!`, for hot reload from the REPL. Unmount tears down a tree's
  subscriptions, so a reload keeps `defonce` state.
- `:width-request` and `:height-request` props.

## [0.0.2] - 2026-07-16

### Fixed

- A Form-1 child that read its own reactives re-rendered with the args it got
  on mount. The watcher now reads the latest invocation.

### Added

- `on-gui`, `post-to-gui` and `gui-loop-running?`, so a reactive change made
  off the main thread (from an nREPL, say) runs on the GUI loop.

## [0.0.1] - 2026-06-25

First release: reactive atoms over GTK4 through Jolt's FFI.

- Hiccup views with layout props and runtime enum resolution.
- Keyed list reconciliation, including keyed component rows.
- A Pango markup helper, and `:markup` that takes hiccup.
- Extensible widget and signal registries.
