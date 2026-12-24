package com.chavaillaz.appender.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Rejected elements")
class RejectedElementsTest {

    private static RejectedElements<String> measuredByLength() {
        return new RejectedElements<>(String::length);
    }

    @Test
    @DisplayName("Hands over the elements whose delay is over, with their streaks, keeping the others")
    void testTakesWhatIsDue() {
        // Given: readings around the overflow of System.nanoTime(), which can return any value
        long now = Long.MAX_VALUE;
        RejectedElements<String> rejected = measuredByLength();
        rejected.append(new Chunk<>(List.of("a", "bb"), List.of(new FailureRun(2, 1), new FailureRun(1, 1))), now - 1);
        rejected.append(new Chunk<>(List.of("ccc"), List.of(new FailureRun(1, 1))), now + 1);
        rejected.append(new Chunk<>(List.of("dddd"), List.of(new FailureRun(1, 1))), now);

        // When
        Chunk<String> due = rejected.takeDue(now);

        // Then: the one whose delay ends right now included
        assertThat(due.elements()).containsExactly("a", "bb", "dddd");
        assertThat(due.runs()).containsExactly(new FailureRun(2, 1), new FailureRun(1, 2));
        assertThat(rejected.size()).isEqualTo(1);
        assertThat(rejected.bytes()).isEqualTo(3);

        // When: another nanosecond goes by
        Chunk<String> last = rejected.takeDue(now + 1);

        // Then
        assertThat(last.elements()).containsExactly("ccc");
        assertThat(rejected.isEmpty()).isTrue();
        assertThat(rejected.bytes()).isZero();
    }

    @Test
    @DisplayName("Hands over every element, whatever is left of its delay, when asked for all of them")
    void testTakesEverything() {
        // Given
        long now = System.nanoTime();
        RejectedElements<String> rejected = measuredByLength();
        rejected.append(new Chunk<>(List.of("a"), List.of(new FailureRun(1, 1))), now + 60_000_000_000L);
        rejected.append(new Chunk<>(List.of("bb"), List.of(new FailureRun(3, 1))), now);

        // When
        Chunk<String> all = rejected.takeAll();

        // Then
        assertThat(all.elements()).containsExactly("a", "bb");
        assertThat(all.runs()).containsExactly(new FailureRun(1, 1), new FailureRun(3, 1));
        assertThat(rejected.isEmpty()).isTrue();
        assertThat(rejected.bytes()).isZero();
    }

    @Test
    @DisplayName("Puts elements taken out but never sent back in front of the others, with their streaks")
    void testPutsBackInFront() {
        // Given: two elements taken out, and one rejected since
        long now = System.nanoTime();
        RejectedElements<String> rejected = measuredByLength();
        rejected.append(new Chunk<>(List.of("a", "bb"), List.of(new FailureRun(2, 1), new FailureRun(1, 1))), now);
        Chunk<String> taken = rejected.takeDue(now);
        rejected.append(new Chunk<>(List.of("ccc"), List.of(new FailureRun(1, 1))), now);

        // When
        rejected.prepend(taken, now);

        // Then
        assertThat(rejected.bytes()).isEqualTo(6);
        Chunk<String> due = rejected.takeDue(now);
        assertThat(due.elements()).containsExactly("a", "bb", "ccc");
        assertThat(due.runs()).containsExactly(new FailureRun(2, 1), new FailureRun(1, 2));
    }

    @Test
    @DisplayName("Discards the elements set aside first in excess of a count, all of them below zero")
    void testTrimToCount() {
        // Given
        RejectedElements<String> rejected = measuredByLength();
        rejected.append(new Chunk<>(List.of("a", "bb"), List.of()), 0);
        rejected.append(new Chunk<>(List.of("ccc"), List.of()), 0);

        // When
        List<String> within = rejected.trimToCount(3);
        List<String> discarded = rejected.trimToCount(2);

        // Then
        assertThat(within).isNull();
        assertThat(discarded).containsExactly("a");
        assertThatThrownBy(() -> discarded.add("d")).isInstanceOf(UnsupportedOperationException.class);
        assertThat(rejected.size()).isEqualTo(2);
        assertThat(rejected.bytes()).isEqualTo(5);

        // When: there is less than no room left
        List<String> others = rejected.trimToCount(-1);

        // Then
        assertThat(others).containsExactly("bb", "ccc");
        assertThat(rejected.isEmpty()).isTrue();
        assertThat(rejected.bytes()).isZero();
    }

    @Test
    @DisplayName("Discards the elements set aside first until the others fit within a size, all of them below zero")
    void testTrimToBytes() {
        // Given: 6 bytes
        RejectedElements<String> rejected = measuredByLength();
        rejected.append(new Chunk<>(List.of("a", "bb", "ccc"), List.of()), 0);

        // When
        List<String> within = rejected.trimToBytes(6);
        List<String> discarded = rejected.trimToBytes(4);

        // Then
        assertThat(within).isNull();
        assertThat(discarded).containsExactly("a", "bb");
        assertThat(rejected.size()).isEqualTo(1);
        assertThat(rejected.bytes()).isEqualTo(3);

        // When: there is less than no room left
        List<String> others = rejected.trimToBytes(-1);

        // Then
        assertThat(others).containsExactly("ccc");
        assertThat(rejected.isEmpty()).isTrue();
    }

    @Test
    @DisplayName("Never trims by size elements that weigh nothing, however little room is left")
    void testWeightlessElementsAreNotTrimmedBySize() {
        // Given: sizes not being tracked
        RejectedElements<String> rejected = new RejectedElements<>(element -> 0);
        rejected.append(new Chunk<>(List.of("a", "b"), List.of()), 0);

        // When
        List<String> discarded = rejected.trimToBytes(-1);

        // Then
        assertThat(discarded).isNull();
        assertThat(rejected.size()).isEqualTo(2);
    }

}
