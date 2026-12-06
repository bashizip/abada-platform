package com.abada.engine.core.versioning;

import com.abada.engine.api.ApiErrorCode;
import com.abada.engine.api.ApiException;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;

/**
 * The Git source a definition version was deployed from (G2): repository, ref and commit SHA, as given by the
 * deployer (typically a CI job). Abada records these values; it never contacts the Git server to check them.
 *
 * <p>All three are optional, but a repository or ref without a commit is refused: only the commit identifies
 * the deployed source. Repository URLs that carry credentials are refused so that no token is ever stored.
 */
public record DeploymentSource(String repository, String ref, String commit) {
    public static final int MAX_REPOSITORY = 500;
    public static final int MAX_REF = 255;

    private static final Pattern COMMIT = Pattern.compile("[0-9a-fA-F]{7,64}");
    private static final Pattern UNSAFE = Pattern.compile("[\\s\\p{Cntrl}]");

    /** The source described by the request parameters, or null when none was given (deployment as before 1.3). */
    public static DeploymentSource of(String repository, String ref, String commit) {
        String repo = blankToNull(repository);
        String gitRef = blankToNull(ref);
        String sha = blankToNull(commit);
        if (repo == null && gitRef == null && sha == null) {
            return null;
        }
        if (sha == null) {
            throw invalid("sourceCommit is required when sourceRepository or sourceRef is given");
        }
        if (!COMMIT.matcher(sha).matches()) {
            throw invalid("sourceCommit must be a Git commit SHA (7 to 64 hexadecimal characters)");
        }
        if (gitRef != null && (gitRef.length() > MAX_REF || UNSAFE.matcher(gitRef).find())) {
            throw invalid("sourceRef must be at most " + MAX_REF + " characters, without spaces or control characters");
        }
        if (repo != null) {
            if (repo.length() > MAX_REPOSITORY || UNSAFE.matcher(repo).find()) {
                throw invalid("sourceRepository must be at most " + MAX_REPOSITORY
                        + " characters, without spaces or control characters");
            }
            if (carriesCredentials(repo)) {
                throw invalid("sourceRepository must not contain credentials; give the repository URL without them");
            }
        }
        return new DeploymentSource(repo, gitRef, sha.toLowerCase(Locale.ROOT));
    }

    /**
     * An HTTP(S) URL with any user info ({@code https://token@host/...}) or any URL with a password
     * ({@code scheme://user:password@host/...}). A plain SSH user such as {@code git@host:org/repo.git}
     * or {@code ssh://git@host/org/repo.git} is not a credential.
     */
    static boolean carriesCredentials(String repository) {
        int schemeEnd = repository.indexOf("://");
        if (schemeEnd < 0) {
            return false;
        }
        String scheme = repository.substring(0, schemeEnd).toLowerCase(Locale.ROOT);
        String rest = repository.substring(schemeEnd + 3);
        int slash = rest.indexOf('/');
        String authority = slash < 0 ? rest : rest.substring(0, slash);
        int at = authority.lastIndexOf('@');
        if (at < 0) {
            return false;
        }
        String userInfo = authority.substring(0, at);
        return scheme.startsWith("http") || userInfo.contains(":");
    }

    private static String blankToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static ApiException invalid(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, ApiErrorCode.INVALID_REQUEST, message);
    }
}
