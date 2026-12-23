package id.keydeck.app;

/**
 * Common transport API for KeyDeck clients.
 * Implemented by the Wi-Fi WebSocket client (DeckSocketClient).
 */
interface DeckTransport {

    interface Listener {
        void onSocketOpen();

        void onSocketClosed(String reason);

        /** Text message from the server (for example a screen frame). */
        void onServerMessage(String text);
    }

    void sendKey(int code, boolean down);

    void sendMove(int dx, int dy);

    void sendButton(String name, boolean down);

    void sendWheel(int steps);

    /** Absolute pointer move in 0..1 screen coordinates; down: 1 press, 0 release, -1 move only. */
    void sendPointer(float x, float y, int down);

    /** Ask the server to start or stop sending screen frames; {@code h264} asks for H.264 first. */
    void sendStream(boolean on, boolean h264);

    /** Ask the server to start or stop sending PC audio. */
    void sendAudio(boolean on);

    /** Route laptop audio to the phone only (true) or normal laptop audio (false). */
    void sendAudioPhoneOnly(boolean on);

    /** Ask the server to fit its display to this aspect (px); 0, 0 restores it. */
    void sendScreenFit(int width, int height);

    /** Gamepad state: button bitmask (0..8191) and analog stick -1..1. */
    void sendGamepad(int mask, float analogX, float analogY);

    /** Ask for the list of PC actions, now and after every change. */
    void sendActionList();

    /** Start an action of the PC by its ID. */
    void sendAction(String id);

    void sendReset();

    void sendText(String text);

    void close();

    void shutdown();
}
