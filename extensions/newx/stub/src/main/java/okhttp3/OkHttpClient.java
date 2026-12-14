package okhttp3;

import java.util.Collections;
import java.util.List;

public class OkHttpClient {
    public static final class Builder {
        public Builder addNetworkInterceptor(Interceptor interceptor) {
            return this;
        }

        public List<Interceptor> networkInterceptors() {
            return Collections.emptyList();
        }
    }
}
