package ink.tuanzi.neomacros.fabric.web.v1;

import java.util.List;

/**
 * The running services: every loaded package that exports a
 * {@code service} object, with its methods and its call counter.
 *
 * @param services the running services, in registration order
 */
public record RuntimeServicesResponse(List<RuntimeServiceView> services) {

    /** One running service as the panel sees it. */
    public record RuntimeServiceView(
            String id,
            List<String> methods,
            long calls) {
    }
}
