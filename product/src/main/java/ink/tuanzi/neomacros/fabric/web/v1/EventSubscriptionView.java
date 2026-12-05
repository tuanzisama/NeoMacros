package ink.tuanzi.neomacros.fabric.web.v1;

/**
 * One event subscription a loaded package holds (made with
 * {@code neo.events.on} / {@code onSync} / {@code waitFor}).
 *
 * @param pattern  the event name, or the wildcard prefix ({@code tick:*})
 * @param wildcard whether the pattern matches a family of events
 * @param sync     whether the handler runs synchronously on the game thread
 */
public record EventSubscriptionView(String pattern, boolean wildcard, boolean sync) {
}
