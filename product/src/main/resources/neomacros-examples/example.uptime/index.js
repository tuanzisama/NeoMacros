// Service example: reports the session uptime every 5 minutes.
//
// A package with "lifecycle": "always" loads at game start and unloads at
// quit. It can be stopped and started by hand (/neomacros stop|start
// example.uptime, or from the panel). Long-running work belongs in a
// periodic timer, not in a blocking loop:
//   neo.thread.every(ms, fn)              fn on the package's event loop
//   neo.thread.after(ms, fn)              fn once, after ms
//   neo.thread.everyTick(count, fn)       counted in game ticks (20/s)
//   neo.thread.afterTick(count, fn)
// Timers end with the package's event loop when it unloads.
//
// onLoad is a notification: the host calls it after the load and does not
// wait for it, so it may start long-running work. An error thrown inside
// (or a rejected promise) is recorded as a runtime error of the package.
//
// Activation (key bindings, event subscriptions, background tasks, initial
// state) belongs in onLoad. The top level is for imports and definitions,
// and must stay safe when another package imports this one.

/** Called after the package loaded, on every load; the host does not wait for it. */
export function onLoad() {
    const started = Date.now();
    neo.thread.every(300_000, () => { // 5 minutes
        const minutes = Math.floor((Date.now() - started) / 60_000);
        neo.chat.log('[uptime] this session has run for ' + minutes + ' minutes');
    });
}
