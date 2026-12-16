package pl.codelobby.runner.api;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.charset.CharacterCodingException;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import pl.codelobby.runner.core.RequestValidationException;
import pl.codelobby.runner.core.ValidationErrorCode;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.LogicalType;

/** Shared strict decoding for internal Run and Submit, without logging request contents. */
final class InternalJsonRequestReader {
    static final int MAX_REQUEST_BYTES = 8_000_000;
    static final int FROZEN_REQUEST_BYTES = 20_000_000;
    static final int RANKING_REQUEST_BYTES = 72_000_000;

    static int limitFor(String path) {
        return switch (path) {
            case "/internal/v1/frozen-runs", "/internal/v1/frozen-evaluation-jobs" -> FROZEN_REQUEST_BYTES;
            case "/internal/v1/speed-ranking/jobs", "/internal/v1/speed-ranking/jobs/with-references" -> RANKING_REQUEST_BYTES;
            case "/internal/v1/speed-ranking/check-references" -> FROZEN_REQUEST_BYTES;
            default -> MAX_REQUEST_BYTES;
        };
    }
    private static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                    DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                    DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES,
                    DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .withCoercionConfig(LogicalType.Textual, config -> config
                    .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
            .build();

    <T> T read(HttpServletRequest request, Class<T> type) throws IOException, HttpMediaTypeNotSupportedException {
        return read(request, type, MAX_REQUEST_BYTES);
    }

    <T> T read(HttpServletRequest request, Class<T> type, int maxBytes)
            throws IOException, HttpMediaTypeNotSupportedException {
        var mediaType = MediaType.parseMediaType(request.getContentType());
        String encoding = request.getHeader("Content-Encoding");
        if ((mediaType.getCharset() != null && !mediaType.getCharset().equals(StandardCharsets.UTF_8))
                || (encoding != null && !encoding.equalsIgnoreCase("identity"))) {
            throw new HttpMediaTypeNotSupportedException("Only uncompressed UTF-8 JSON is supported");
        }
        // Read at most one byte past the ceiling, including chunked requests without Content-Length.
        if (request.getContentLengthLong() > maxBytes) {
            throw new RequestValidationException(ValidationErrorCode.PAYLOAD_TOO_LARGE, "Payload too large.");
        }
        byte[] body = request.getInputStream().readNBytes(maxBytes + 1);
        if (body.length > maxBytes) {
            throw new RequestValidationException(ValidationErrorCode.PAYLOAD_TOO_LARGE, "Payload too large.");
        }
        T input;
        try {
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
            input = MAPPER.readValue(json, type);
        } catch (JacksonException | CharacterCodingException exception) {
            // Only request decoding is a client error. Parser failures in an executor are server errors.
            throw new RequestValidationException(ValidationErrorCode.INVALID_REQUEST, "Invalid request.");
        }
        return input;
    }
}
