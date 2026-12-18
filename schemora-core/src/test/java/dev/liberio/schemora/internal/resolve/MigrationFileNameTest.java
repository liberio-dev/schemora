package dev.liberio.schemora.internal.resolve;

import dev.liberio.schemora.SchemoraException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MigrationFileNameTest {

    @Test
    void parsesVersioned() {
        MigrationFileName name = MigrationFileName.parse("V5_1__add_order_status.sql");
        assertThat(name.getVersion().toString()).isEqualTo("5.1");
        assertThat(name.getDescription()).isEqualTo("add order status");
        assertThat(name.isRepeatable()).isFalse();
    }

    @Test
    void parsesRepeatable() {
        MigrationFileName name = MigrationFileName.parse("R__refresh_view.sql");
        assertThat(name.isRepeatable()).isTrue();
        assertThat(name.getDescription()).isEqualTo("refresh view");
    }

    @Test
    void ignoresNonMigrations() {
        assertThat(MigrationFileName.parse("README.md")).isNull();
        assertThat(MigrationFileName.parse("beforeMigrate.sql")).isNull();
        assertThat(MigrationFileName.parse("U5__undo_status.sql")).isNull();
    }

    @Test
    void rejectsMalformedVersionedNamesInsteadOfSilentlySkippingThem() {
        assertThatThrownBy(() -> MigrationFileName.parse("V5_add_status.sql"))
                .isInstanceOf(SchemoraException.class).hasMessageContaining("missing '__'");
        assertThatThrownBy(() -> MigrationFileName.parse("V__add_status.sql"))
                .isInstanceOf(SchemoraException.class).hasMessageContaining("missing version");
        assertThatThrownBy(() -> MigrationFileName.parse("V5x__add_status.sql"))
                .isInstanceOf(SchemoraException.class).hasMessageContaining("Invalid version");
        assertThatThrownBy(() -> MigrationFileName.parse("V5__.sql"))
                .isInstanceOf(SchemoraException.class).hasMessageContaining("missing description");
    }
}
