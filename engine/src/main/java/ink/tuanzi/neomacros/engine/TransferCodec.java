package ink.tuanzi.neomacros.engine;

import ink.tuanzi.neomacros.core.runtime.ServiceFailure;
import org.graalvm.polyglot.Value;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The service channel's transfer codec: guest values to neutral data and
 * back, bounded by the contract (JSON-shaped data only — primitives, plain
 * objects, arrays; functions, promises, and handles do not cross; depth 16,
 * 256 KiB serialized, 10 000 array elements).
 */
final class TransferCodec {

    /** How deep a transferred value may nest. */
    static final int MAX_DEPTH = 16;
    /** The serialized size cap of one transferred value. */
    static final int MAX_BYTES = 256 * 1024;
    /** The element cap of one transferred array. */
    static final int MAX_ELEMENTS = 10_000;

    private final String service;
    private final String method;

    TransferCodec(String service, String method) {
        this.service = service;
        this.method = method;
    }

    /** The export the codec is bound to (the service id from the caller's side). */
    String serviceTarget() {
        return service;
    }

    /** The method the codec is bound to. */
    String methodTarget() {
        return method;
    }

    private ServiceFailure notTransferable(String what) {
        return new ServiceFailure(ServiceFailure.NOT_TRANSFERABLE, service, method,
                what + " is not transferable (services carry JSON-shaped data:"
                        + " primitives, plain objects, arrays)");
    }

    /** Converts one guest value into neutral data, enforcing the contract. */
    Object guestToNeutral(Value value, int depth) {
        if (depth > MAX_DEPTH) {
            throw notTransferable("a value deeper than " + MAX_DEPTH + " levels");
        }
        if (value == null || value.isNull()) {
            return null;
        }
        if (value.isBoolean()) {
            return value.asBoolean();
        }
        if (value.isNumber()) {
            return value.as(Number.class);
        }
        if (value.isString()) {
            return value.asString();
        }
        if (value.hasArrayElements()) {
            long size = value.getArraySize();
            if (size > MAX_ELEMENTS) {
                throw notTransferable("an array of " + size + " elements");
            }
            List<Object> out = new ArrayList<>((int) size);
            for (long i = 0; i < size; i++) {
                out.add(guestToNeutral(value.getArrayElement(i), depth + 1));
            }
            return out;
        }
        if (value.isHostObject() || value.hasMember("__cell") || value.hasMember("__neoCell")) {
            throw notTransferable("a host handle");
        }
        if (value.canExecute() || value.canInstantiate()) {
            throw notTransferable("an executable value");
        }
        if (value.hasMembers()) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (String key : value.getMemberKeys()) {
                out.put(key, guestToNeutral(value.getMember(key), depth + 1));
            }
            return out;
        }
        var meta = value.getMetaObject();
        throw notTransferable(meta == null ? "an opaque" : "a " + meta.getMetaSimpleName() + " value");
    }

    /** Converts neutral data into a guest value the target context can use. */
    Object neutralToGuest(Object value, int depth) {
        if (depth > MAX_DEPTH) {
            throw notTransferable("a value deeper than " + MAX_DEPTH + " levels");
        }
        if (value == null
                || value instanceof String || value instanceof Boolean
                || value instanceof Number) {
            return value;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                out.put(String.valueOf(entry.getKey()),
                        neutralToGuest(entry.getValue(), depth + 1));
            }
            return out;
        }
        if (value instanceof List<?> list) {
            if (list.size() > MAX_ELEMENTS) {
                throw notTransferable("an array of " + list.size() + " elements");
            }
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(neutralToGuest(item, depth + 1));
            }
            return out;
        }
        throw notTransferable("a " + value.getClass().getSimpleName() + " value");
    }

    /** The serialized size of one neutral value (the contract's 256 KiB cap). */
    long sizeOf(Object value) {
        StringBuilder out = new StringBuilder();
        write(out, value, 0);
        return out.toString().getBytes(StandardCharsets.UTF_8).length;
    }

    private void write(StringBuilder out, Object value, int depth) {
        if (depth > MAX_DEPTH) {
            out.append("...");
            return;
        }
        if (value == null) {
            out.append("null");
        } else if (value instanceof String text) {
            out.append('"').append(text.replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        } else if (value instanceof Object[] array) {
            write(out, java.util.Arrays.asList(array), depth);
        } else if (value instanceof List<?> list) {
            out.append('[');
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                write(out, list.get(i), depth + 1);
            }
            out.append(']');
        } else if (value instanceof Map<?, ?> map) {
            out.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                write(out, String.valueOf(entry.getKey()), depth + 1);
                out.append(':');
                write(out, entry.getValue(), depth + 1);
            }
            out.append('}');
        } else {
            out.append(value);
        }
    }
}
