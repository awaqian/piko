package okhttp3;

public final class Response {
    public String header(String name) {
        return null;
    }

    public Builder newBuilder() {
        return new Builder();
    }

    public static class Builder {
        public Builder header(String name, String value) {
            return this;
        }

        public Response build() {
            return new Response();
        }
    }
}
