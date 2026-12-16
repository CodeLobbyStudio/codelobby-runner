package pl.codelobby.runner.sandbox.judge0;

import java.net.URI;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Trusted deployment settings, independent of participant execution budgets.
 *
 * <p>{@code authnToken} is Judge0's optional {@code AUTHN_TOKEN}; blank disables the header.
 * {@code rankingBaseUrl} is the optional origin of a dedicated speed-ranking engine; blank means the
 * ranking jobs use {@code baseUrl}. It is bound as text because the strict binder reports a blank
 * value converted to a {@code null} URI as unbound; {@link #rankingOrigin()} is the validated origin.
 */
@ConfigurationProperties(prefix = "runner.judge0", ignoreUnknownFields = false)
public record Judge0Properties(
        @DefaultValue("http://127.0.0.1:2359") URI baseUrl,
        @DefaultValue("1001") int javaLanguageId,
        @DefaultValue("2s") Duration connectTimeout,
        @DefaultValue("10s") Duration requestTimeout,
        @DefaultValue("500ms") Duration pollInterval,
        @DefaultValue("60s") Duration resultTimeout,
        @DefaultValue("") String authnToken,
        @DefaultValue("") String rankingBaseUrl) {

    private static final int MAX_AUTHN_TOKEN_LENGTH = 4096;

    @ConstructorBinding
    public Judge0Properties {
        baseUrl = origin(baseUrl, "Judge0 base URL");
        if (rankingBaseUrl == null || rankingBaseUrl.isBlank()) {
            rankingBaseUrl = "";
        } else {
            URI ranking;
            try {
                ranking = new URI(rankingBaseUrl);
            } catch (java.net.URISyntaxException exception) {
                throw new IllegalArgumentException("Judge0 ranking base URL must be an HTTP(S) origin without credentials");
            }
            rankingBaseUrl = origin(ranking, "Judge0 ranking base URL").toString();
        }
        authnToken = authnToken == null || authnToken.isBlank() ? "" : authnToken;
        // Only visible ASCII: no CR/LF header injection, no control characters, no silently trimmed spaces.
        // The message never contains the value.
        if (authnToken.length() > MAX_AUTHN_TOKEN_LENGTH
                || !authnToken.chars().allMatch(character -> character >= 0x21 && character <= 0x7e)) {
            throw new IllegalArgumentException("Judge0 authentication token must be visible ASCII without whitespace");
        }
        if (javaLanguageId < 1) {
            throw new IllegalArgumentException("Judge0 Java language ID must be positive");
        }
        requirePositiveMillis(connectTimeout, "connect-timeout");
        requirePositiveMillis(requestTimeout, "request-timeout");
        requirePositiveMillis(pollInterval, "poll-interval");
        requirePositiveMillis(resultTimeout, "result-timeout");
        if (connectTimeout.compareTo(requestTimeout) > 0
                || requestTimeout.compareTo(resultTimeout) > 0
                || pollInterval.compareTo(resultTimeout) >= 0) {
            throw new IllegalArgumentException("Judge0 timeout settings are inconsistent");
        }
    }

    /** Settings without authentication or a separate ranking engine. */
    public Judge0Properties(URI baseUrl, int javaLanguageId, Duration connectTimeout, Duration requestTimeout,
                            Duration pollInterval, Duration resultTimeout) {
        this(baseUrl, javaLanguageId, connectTimeout, requestTimeout, pollInterval, resultTimeout, "", "");
    }

    /** Whether a Judge0 authentication header is sent with every request. */
    public boolean authenticated() {
        return !authnToken.isEmpty();
    }

    /** The effective speed-ranking origin: the dedicated engine, or {@code baseUrl} when none is set. */
    public URI rankingOrigin() {
        return rankingBaseUrl.isEmpty() ? baseUrl : URI.create(rankingBaseUrl);
    }

    /** Whether speed-ranking jobs use a different Judge0 origin than ordinary executions. */
    public boolean separateRankingEngine() {
        return !rankingOrigin().equals(baseUrl);
    }

    /** The same budgets and credential, addressed to the speed-ranking origin. */
    public Judge0Properties forRanking() {
        return new Judge0Properties(rankingOrigin(), javaLanguageId, connectTimeout, requestTimeout,
                pollInterval, resultTimeout, authnToken, "");
    }

    @Override
    public String toString() {
        return "Judge0Properties[baseUrl=" + baseUrl + ", javaLanguageId=" + javaLanguageId
                + ", connectTimeout=" + connectTimeout + ", requestTimeout=" + requestTimeout
                + ", pollInterval=" + pollInterval + ", resultTimeout=" + resultTimeout
                + ", authnToken=" + (authenticated() ? "<redacted>" : "<none>")
                + ", rankingBaseUrl=" + rankingOrigin() + "]";
    }

    private static URI origin(URI url, String name) {
        if (url == null || !("http".equalsIgnoreCase(url.getScheme())
                || "https".equalsIgnoreCase(url.getScheme()))
                || url.getHost() == null || url.getRawUserInfo() != null
                || url.getRawQuery() != null || url.getRawFragment() != null
                || (url.getRawPath() != null && !url.getRawPath().isEmpty()
                    && !url.getRawPath().equals("/"))
                || url.getPort() == 0 || url.getPort() > 65535) {
            throw new IllegalArgumentException(name + " must be an HTTP(S) origin without credentials");
        }
        // Store one form so endpoint paths can be appended without a double slash.
        if (url.toString().endsWith("/")) {
            return URI.create(url.toString().substring(0, url.toString().length() - 1));
        }
        return url;
    }

    private static void requirePositiveMillis(Duration value, String name) {
        if (value == null || value.compareTo(Duration.ofMillis(1)) < 0) {
            throw new IllegalArgumentException("Judge0 " + name + " must be at least 1ms");
        }
    }
}
