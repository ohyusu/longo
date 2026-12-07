package io.github.ohyusu.longo.product.provider.openai;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSink;

/** Prevent transport follow-ups from replaying a model request body. */
final class SingleDispatchRequest {
    private SingleDispatchRequest() {}

    static Response intercept(Interceptor.Chain chain) throws IOException {
        var request = chain.request();
        RequestBody source = request.body();
        if (source == null) {
            return chain.proceed(request);
        }
        AtomicBoolean written = new AtomicBoolean();
        RequestBody body = new RequestBody() {
            @Override public MediaType contentType() { return source.contentType(); }
            @Override public long contentLength() throws IOException { return source.contentLength(); }
            @Override public boolean isOneShot() { return true; }
            @Override public void writeTo(BufferedSink sink) throws IOException {
                if (!written.compareAndSet(false, true)) {
                    throw new IOException("Model request body cannot be replayed");
                }
                source.writeTo(sink);
            }
        };
        return chain.proceed(request.newBuilder().method(request.method(), body).build());
    }
}
