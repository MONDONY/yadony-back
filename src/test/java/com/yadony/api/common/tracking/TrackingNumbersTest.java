package com.yadony.api.common.tracking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class TrackingNumbersTest {

    private static final Pattern FORMAT = Pattern.compile("^DON-[ABCDEFGHJKMNPQRSTUVWXYZ23456789]{8}$");

    @Test
    void random_hasDonPrefixAndEightCharsFromAlphabet() {
        for (int i = 0; i < 1_000; i++) {
            assertThat(TrackingNumbers.random()).matches(FORMAT);
        }
    }

    @Test
    void allocate_returnsFreeNumberOnFirstTry() {
        List<String> asked = new ArrayList<>();
        TrackingNumberRegistry registry = tn -> {
            asked.add(tn);
            return false;
        };

        String allocated = new TrackingNumberAllocator(List.of(registry)).allocate();

        assertThat(allocated).matches(FORMAT);
        assertThat(asked).containsExactly(allocated);
    }

    @Test
    void allocate_retriesWhileARegistryReportsTaken() {
        List<String> asked = new ArrayList<>();
        TrackingNumberRegistry registry = tn -> {
            asked.add(tn);
            return asked.size() <= 2;
        };

        String allocated = new TrackingNumberAllocator(List.of(registry)).allocate();

        assertThat(asked).hasSize(3);
        assertThat(allocated).isEqualTo(asked.get(2)).matches(FORMAT);
    }

    @Test
    void allocate_consultsEveryRegistry() {
        List<String> askedFree = new ArrayList<>();
        List<String> askedTaken = new ArrayList<>();
        TrackingNumberRegistry free = tn -> {
            askedFree.add(tn);
            return false;
        };
        TrackingNumberRegistry takenOnce = tn -> {
            askedTaken.add(tn);
            return askedTaken.size() == 1;
        };

        String allocated = new TrackingNumberAllocator(List.of(free, takenOnce)).allocate();

        assertThat(askedTaken).hasSize(2);
        assertThat(allocated).isEqualTo(askedTaken.get(1));
    }

    @Test
    void allocate_failsAfterFiveCollisions() {
        List<String> asked = new ArrayList<>();
        TrackingNumberRegistry registry = tn -> {
            asked.add(tn);
            return true;
        };
        TrackingNumberAllocator allocator = new TrackingNumberAllocator(List.of(registry));

        assertThatThrownBy(allocator::allocate).isInstanceOf(IllegalStateException.class);
        assertThat(asked).hasSize(5);
    }

    @Test
    void normalize_acceptsCaseSpacesDashAndScannerLineBreaks() {
        for (String raw : new String[] {"DON-77B1MN3P", "don-77b1mn3p", " DON77B1MN3P ", "don 77b1mn3p",
                "Don-77B1 MN3P", "don 77b1mn3p\r\n"}) {
            assertThat(TrackingNumbers.normalize(raw)).as(raw).contains("DON-77B1MN3P");
        }
    }

    @Test
    void normalize_rejectsAnythingElse() {
        for (String raw : new String[] {null, "", "  ", "DON-77B1MN3", "DON-77B1MN3PX", "ABC-77B1MN3P",
                "DON-77B1MN3?", "https://yadony.com/c/abc"}) {
            assertThat(TrackingNumbers.normalize(raw)).as(String.valueOf(raw)).isEmpty();
        }
    }
}
