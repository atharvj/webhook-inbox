package dev.webhookinbox;

import java.io.ByteArrayOutputStream;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

record ResponsePreview(String contentType, String body, boolean truncated) {

    static final int MAX_BYTES = 8192;

    static HttpResponse.BodySubscriber<ResponsePreview> subscriber(HttpResponse.ResponseInfo response) {
        String type = response.headers().firstValue("content-type").orElse("")
                .split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        boolean textual = "text/plain".equals(type) || "application/json".equals(type)
                || type.matches("application/[a-z0-9!#$&^_.-]+\\+json");
        return new PreviewSubscriber(textual ? type : null);
    }

    private static final class PreviewSubscriber implements HttpResponse.BodySubscriber<ResponsePreview> {

        private final CompletableFuture<ResponsePreview> result = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final String contentType;
        private Flow.Subscription subscription;

        PreviewSubscriber(String contentType) {
            this.contentType = contentType;
        }

        @Override
        public CompletionStage<ResponsePreview> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription next) {
            subscription = next;
            next.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                int remaining = buffer.remaining();
                int take = contentType == null ? 0 : Math.min(MAX_BYTES - bytes.size(), remaining);
                if (take > 0) {
                    byte[] chunk = new byte[take];
                    buffer.get(chunk);
                    bytes.writeBytes(chunk);
                }
                if (take < remaining) {
                    subscription.cancel();
                    complete(true);
                    return;
                }
            }
            subscription.request(1);
        }

        @Override
        public void onError(Throwable error) {
            result.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            complete(false);
        }

        private void complete(boolean truncated) {
            if (contentType == null) {
                result.complete(null);
                return;
            }
            try {
                String text = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.IGNORE).onUnmappableCharacter(CodingErrorAction.IGNORE)
                        .decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
                result.complete(new ResponsePreview(contentType, text, truncated));
            } catch (CharacterCodingException error) {
                result.completeExceptionally(error);
            }
        }
    }
}
