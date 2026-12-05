package ink.tuanzi.neomacros.fabric.web.v1;

import ink.tuanzi.neomacros.fabric.web.api.NmDesc;

import java.util.List;

/**
 * The runtime registration of one package: what it hooked into, as the host
 * sees it right now. The manifest declares no trigger any more, so this is
 * the authoritative answer to "what does this package attach to" — while it
 * is loaded. While it is not, only the remembered key bindings and the
 * declared dependencies are listed.
 *
 * @param id           the package id
 * @param running      whether the package is loaded right now
 * @param hooks        the lifecycle hooks its entry exports, in lifecycle order
 * @param keybindings  every key binding the registry remembers for it
 * @param events       the event subscriptions it holds while loaded
 * @param commands     the client commands it registered while loaded
 * @param dependencies the code dependencies it declares
 * @param services     the service dependencies it declares
 */
public record RuntimePackage(
        String id,
        boolean running,
        @NmDesc("The exported lifecycle hooks: onLoad, onUnload, onWorldJoin, onWorldLeave,"
                + " onInstall, onUpdate") List<String> hooks,
        List<KeybindingView> keybindings,
        List<EventSubscriptionView> events,
        List<String> commands,
        List<DependencyView> dependencies,
        List<DependencyView> services) {
}
