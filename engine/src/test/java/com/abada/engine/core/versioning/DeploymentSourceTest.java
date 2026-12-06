package com.abada.engine.core.versioning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.abada.engine.api.ApiException;
import org.junit.jupiter.api.Test;

class DeploymentSourceTest {

    private static final String SHA = "0123456789ABCDEF0123456789abcdef01234567";

    @Test
    void noFieldsMeansNoSource() {
        assertThat(DeploymentSource.of(null, null, null)).isNull();
        assertThat(DeploymentSource.of(" ", "", null)).isNull();
    }

    @Test
    void keepsTheFieldsAndLowercasesTheCommit() {
        DeploymentSource source = DeploymentSource.of(" https://github.com/acme/loans.git ", "refs/heads/main", SHA);
        assertThat(source.repository()).isEqualTo("https://github.com/acme/loans.git");
        assertThat(source.ref()).isEqualTo("refs/heads/main");
        assertThat(source.commit()).isEqualTo(SHA.toLowerCase());
        assertThat(DeploymentSource.of(null, null, "abc1234").commit()).isEqualTo("abc1234");
        // SHA-256 object names (64 hex characters) are accepted too.
        assertThat(DeploymentSource.of(null, null, "a".repeat(64))).isNotNull();
    }

    @Test
    void aRepositoryOrRefWithoutACommitIsRefused() {
        assertThatThrownBy(() -> DeploymentSource.of("https://github.com/acme/loans", null, null))
                .isInstanceOf(ApiException.class).hasMessageContaining("sourceCommit is required");
        assertThatThrownBy(() -> DeploymentSource.of(null, "main", " "))
                .isInstanceOf(ApiException.class).hasMessageContaining("sourceCommit is required");
    }

    @Test
    void anInvalidCommitIsRefused() {
        for (String commit : new String[] {"abc12", "main", "g123456789", "a".repeat(65), "abc 1234"}) {
            assertThatThrownBy(() -> DeploymentSource.of(null, null, commit)).as(commit)
                    .isInstanceOf(ApiException.class).hasMessageContaining("Git commit SHA");
        }
    }

    @Test
    void anUnsafeOrTooLongRefOrRepositoryIsRefused() {
        assertThatThrownBy(() -> DeploymentSource.of(null, "main\nX-Injected: 1", SHA))
                .isInstanceOf(ApiException.class).hasMessageContaining("sourceRef");
        assertThatThrownBy(() -> DeploymentSource.of(null, "r".repeat(256), SHA))
                .isInstanceOf(ApiException.class).hasMessageContaining("sourceRef");
        assertThatThrownBy(() -> DeploymentSource.of("https://x/" + "r".repeat(500), null, SHA))
                .isInstanceOf(ApiException.class).hasMessageContaining("sourceRepository");
    }

    @Test
    void aRepositoryUrlWithCredentialsIsRefused() {
        for (String url : new String[] {"https://ghp_secret@github.com/acme/loans.git",
                "https://x-access-token:ghs_secret@github.com/acme/loans.git",
                "HTTP://user@git.local/acme/loans", "ssh://git:password@git.local/acme/loans.git"}) {
            assertThatThrownBy(() -> DeploymentSource.of(url, null, SHA)).as(url)
                    .isInstanceOf(ApiException.class).hasMessageContaining("credentials");
        }
        // A plain SSH user is an account name, not a credential.
        assertThat(DeploymentSource.of("git@github.com:acme/loans.git", null, SHA)).isNotNull();
        assertThat(DeploymentSource.of("ssh://git@git.local:2222/acme/loans.git", null, SHA)).isNotNull();
        assertThat(DeploymentSource.of("https://git.local/acme/loans@v2", null, SHA)).isNotNull();
    }
}
