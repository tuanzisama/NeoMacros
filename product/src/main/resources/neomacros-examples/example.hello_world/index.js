// Event example: greets you when a world is joined.
//
// A package subscribes to events in code:
//   neo.events.on(name, handler)       handler(ev) runs on the package's
//                                      own event loop
//   neo.events.onSync(name, handler)   handler runs on the game thread;
//                                      returning false cancels the event
//   neo.events.waitFor(name)           a promise of the next occurrence
// Subscriptions made from onLoad are released automatically when the
// package unloads (reload, world leave, quit) - no manual cleanup.
//
// This package declares "lifecycle": "world", so it loads when a world is
// joined and unloads when the world is left. onLoad therefore runs right
// before world:join fires: a package that wants that event subscribes to
// it in onLoad.
//
// Activation (event subscriptions, key bindings, background tasks, initial
// state) belongs in onLoad. The top level is for imports and definitions,
// and must stay safe when another package imports this one.

/** Called after the package loaded, on every load; the host does not wait for it. */
export function onLoad() {
    neo.events.on('world:join', () => {
        neo.chat.log('[hello-world] welcome back! your NeoMacros event package is running.');
    });
}
