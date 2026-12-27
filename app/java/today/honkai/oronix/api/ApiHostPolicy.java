package today.honkai.oronix.api;

/** Host foreground/privacy policy injected per API endpoint/call. Fail-closed when absent. */
public interface ApiHostPolicy {
    ApiHostPolicy FAIL_CLOSED = new ApiHostPolicy() {
        @Override public boolean isHostForeground() { return false; }
        @Override public boolean isPrivacyLocked() { return true; }
        @Override public void beginExternalIntentGrace() {}
    };

    boolean isHostForeground();
    boolean isPrivacyLocked();
    void beginExternalIntentGrace();

    static ApiHostPolicy orFailClosed(ApiHostPolicy policy) {
        return policy != null ? policy : FAIL_CLOSED;
    }
}
