package dev.liberio.schemora.internal.resolve;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MigrationVersionTest {

    @Test
    void ordersNumericallyLikeFlyway() {
        List<MigrationVersion> versions = new ArrayList<MigrationVersion>();
        for (String v : Arrays.asList("10", "2", "1.1", "1", "1.10", "1.2", "1_3")) {
            versions.add(MigrationVersion.parse(v));
        }
        Collections.sort(versions);
        assertThat(versions).extracting(Object::toString)
                .containsExactly("1", "1.1", "1.2", "1.3", "1.10", "2", "10");
    }

    @Test
    void trailingZerosAreEqual() {
        assertThat(MigrationVersion.parse("1.0")).isEqualTo(MigrationVersion.parse("1"));
        assertThat(MigrationVersion.parse("1.0").hashCode()).isEqualTo(MigrationVersion.parse("1").hashCode());
    }

    @Test
    void handlesVeryLargeNumbers() {
        assertThat(MigrationVersion.parse("20261202153000").isNewerThan(MigrationVersion.parse("20261202152959")))
                .isTrue();
    }

    @Test
    void rejectsGarbage() {
        assertThatThrownBy(() -> MigrationVersion.parse("1.a")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MigrationVersion.parse("1..2")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MigrationVersion.parse("")).isInstanceOf(IllegalArgumentException.class);
    }
}
