package id.keydeck.app;

/**
 * Named bridge between the socket client and the activity.
 * Kept as a top-level class on purpose: anonymous inner classes produce
 * class files that some D8 versions fail to dex.
 */
final class DeckBridge implements DeckTransport.Listener {

    interface Callback {
        void onSocketOpen();

        void onSocketClosed(String reason);

        void onServerMessage(String text);
    }

    private final Callback callback;

    DeckBridge(Callback callback) {
        this.callback = callback;
    }

    @Override
    public void onSocketOpen() {
        callback.onSocketOpen();
    }

    @Override
    public void onSocketClosed(String reason) {
        callback.onSocketClosed(reason);
    }

    @Override
    public void onServerMessage(String text) {
        callback.onServerMessage(text);
    }
}
