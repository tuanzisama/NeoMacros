// Key binding example: press J and the package prints a chat line.
//
// The manifest (neomacro.json) states what the package is: its identity
// (package_id = <author>.<name>, version, author), when the host loads it
// ("lifecycle": "always" at game start, "world" on world join, "manual"
// only when started by hand), and what it needs (dependencies,
// permissions). It declares no trigger: keys and events are registered in
// code.
//
// A key binding is registered with neo.input.bindKey:
//   neo.input.bindKey(name, keyName, handler, options?)
//     name      unique inside this package ([a-z0-9_]); the controls menu
//               lists the binding as <package_id>/<name>
//     keyName   the default key; a key the player picks in Options >
//               Controls wins over it and survives restarts
//     options   { on: 'keypress' | 'keydown' | 'keyup', modifiers: [...],
//                 label: 'Say hello' }
//               on 'keypress' (the default) the handler fires on every
//               press and repeats while the key is held; 'keydown' and
//               'keyup' fire once per edge. modifiers: 'ctrl', 'shift',
//               'alt' - all of them must be held.
// The handler receives one press:
//   ev = { event, key, code, clicks, modifiers }
//     event      'keypress' | 'keydown' | 'keyup'
//     key        the bound key, e.g. 'key.keyboard.j'
//     code       the raw key code
//     clicks     presses queued (press edge)
//     modifiers  the modifiers held right now
// It returns a Subscription; sub.cancel() unbinds.
//
// Activation (key bindings, event subscriptions, background tasks, initial
// state) belongs in onLoad. The top level is for imports and definitions,
// and must stay safe when another package imports this one.

function onJ(ev) {
    neo.chat.log('[hello-key] you pressed ' + ev.key);
}

/** Called after the package loaded, on every load; the host does not wait for it. */
export function onLoad() {
    neo.input.bindKey('hello', 'key.keyboard.j', onJ, { label: 'Say hello' });
}
