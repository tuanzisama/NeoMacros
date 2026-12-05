package ink.tuanzi.neomacros.core.runtime;

/**
 * One service-call failure with its machine-readable contract fields: the
 * engine renders it to the caller as a guest {@code Error} carrying
 * {@code code}, {@code service}, {@code method}, and (for
 * {@code remote_error}) a {@code remote} object with the service-side
 * message and stack.
 *
 * <p>Codes: {@code not_running}, {@code not_a_service},
 * {@code unknown_method}, {@code timeout}, {@code not_transferable},
 * {@code busy}, {@code remote_error}.</p>
 */
public class ServiceFailure extends RuntimeException {

    /** The target is not loaded (any more). */
    public static final String NOT_RUNNING = "not_running";
    /** The target runs but exports no {@code service}. */
    public static final String NOT_A_SERVICE = "not_a_service";
    /** The service exports no such member, or it is not a function. */
    public static final String UNKNOWN_METHOD = "unknown_method";
    /** The call (or the wait for readiness) exceeded the timeout. */
    public static final String TIMEOUT = "timeout";
    /** An argument or the return value is outside the transferable shape. */
    public static final String NOT_TRANSFERABLE = "not_transferable";
    /** The caller has too many calls in flight. */
    public static final String BUSY = "busy";
    /** The service method threw. */
    public static final String REMOTE_ERROR = "remote_error";

    private final String code;
    private final String service;
    private final String method;
    private final String remoteMessage;
    private final String remoteStack;

    public ServiceFailure(String code, String service, String method, String message) {
        this(code, service, method, message, null, null);
    }

    public ServiceFailure(String code, String service, String method, String message,
                          String remoteMessage, String remoteStack) {
        super(message);
        this.code = code;
        this.service = service;
        this.method = method;
        this.remoteMessage = remoteMessage;
        this.remoteStack = remoteStack;
    }

    /** The machine-readable failure kind. */
    public String code() {
        return code;
    }

    /** The service the call went to. */
    public String service() {
        return service;
    }

    /** The method that was called (null for whole-service failures). */
    public String method() {
        return method;
    }

    /** The service-side exception message ({@code remote_error} only). */
    public String remoteMessage() {
        return remoteMessage;
    }

    /** The service-side exception stack ({@code remote_error} only). */
    public String remoteStack() {
        return remoteStack;
    }
}
