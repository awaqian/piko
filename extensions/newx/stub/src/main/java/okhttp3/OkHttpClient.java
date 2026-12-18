package okhttp3;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class OkHttpClient {
    public static final class Builder {
        private final List<Interceptor> interceptors = new ArrayList<>();

        public Builder addInterceptor(Interceptor interceptor) {
            interceptors.add(interceptor);
            return this;
        }

        public List<Interceptor> interceptors() {
            return interceptors;
        }

        public Builder addNetworkInterceptor(Interceptor interceptor) {
            return this;
        }

        public List<Interceptor> networkInterceptors() {
            return Collections.emptyList();
        }
    }
}
