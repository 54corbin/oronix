package today.honkai.oronix.core;

import java.io.IOException;

// Only the capped read helpers in PosixFs need this type.
final class HttpClient {
    interface CancelToken {
        void check() throws IOException;
    }
}
