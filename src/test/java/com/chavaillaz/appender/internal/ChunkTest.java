package com.chavaillaz.appender.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.chavaillaz.appender.internal.Chunk.Entry;

@DisplayName("Chunk")
class ChunkTest {

    /**
     * An element equal to any other of the same name, yet a distinct instance, as two documents logging the same
     * message are.
     */
    private record Item(String name) {

    }

    private static <T> Entry<T> entry(T element, int streak) {
        return new Entry<>(element, 0, streak, 0);
    }

    @Test
    @DisplayName("Matches the rejected elements by reference, an equal copy rejecting none of them")
    void testRejectionMatchesByReference() {
        // Given
        Item a = new Item("a");
        Item b = new Item("b");
        Chunk<Item> chunk = new Chunk<>(List.of(entry(a, 0), entry(b, 0)));

        // When: the transport reports an equal copy rather than the instance it was given
        Chunk.Rejection<Item> rejection = chunk.rejection(List.of(new Item("a")));

        // Then: nothing is rejected, and the copy is counted as foreign
        assertThat(rejection.rejected().elements()).isEmpty();
        assertThat(rejection.foreign()).isEqualTo(1);
    }

    @Test
    @DisplayName("Rejects an element as many times as the chunk holds it, however many times it is reported")
    void testRejectionFollowsTheChunk() {
        // Given: a chunk holding one instance twice
        Item a = new Item("a");
        Item b = new Item("b");
        Chunk<Item> chunk = new Chunk<>(List.of(entry(a, 0), entry(a, 0), entry(b, 0)));

        // When: the transport reports it three times
        Chunk.Rejection<Item> rejection = chunk.rejection(List.of(a, a, a));

        // Then
        assertThat(rejection.rejected().elements()).containsExactly(a, a);
        assertThat(rejection.foreign()).isZero();
    }

    @Test
    @DisplayName("Hands the rejected elements over with the failure streaks they had")
    void testRejectionKeepsTheStreaksOfTheRejectedElements() {
        // Given: the first element failed twice, the others never did
        Item a = new Item("a");
        Item b = new Item("b");
        Item c = new Item("c");
        Chunk<Item> chunk = new Chunk<>(List.of(entry(a, 2), entry(b, 0), entry(c, 0)));

        // When
        Chunk.Rejection<Item> rejection = chunk.rejection(List.of(c, a));

        // Then: in the order of the chunk, each with its own streak
        assertThat(rejection.rejected().elements()).containsExactly(a, c);
        assertThat(rejection.rejected().entries()).extracting(Entry::streak).containsExactly(2, 0);
    }

    @Test
    @DisplayName("Accepts every element when none is rejected")
    void testRejectionWithoutRejectedElements() {
        // Given
        Item a = new Item("a");
        Chunk<Item> chunk = new Chunk<>(List.of(entry(a, 1)));

        // When
        Chunk.Rejection<Item> rejection = chunk.rejection(List.of());

        // Then
        assertThat(rejection.rejected().size()).isZero();
        assertThat(rejection.foreign()).isZero();
    }

    @Test
    @DisplayName("Sets the rejected elements apart once others are accepted, or once they were apart already")
    void testRejectionSetsTheRejectedElementsApart() {
        // Given
        Item a = new Item("a");
        Item b = new Item("b");
        Chunk<Item> chunk = new Chunk<>(List.of(entry(a, 0), entry(b, 0)));

        // When: one is rejected, then both are, then both are out of a request of rejected elements
        Chunk<Item> partlyRejected = chunk.rejection(List.of(b)).rejected();
        Chunk<Item> rejected = chunk.rejection(List.of(a, b)).rejected();
        Chunk<Item> rejectedAgain = chunk.apart().rejection(List.of(a, b)).rejected();

        // Then: a request accepting nothing may be the sign of an outage, unless it only held rejected elements
        assertThat(partlyRejected.isApart()).isTrue();
        assertThat(rejected.isApart()).isFalse();
        assertThat(rejectedAgain.isApart()).isTrue();
    }

    @Test
    @DisplayName("Keeps elements apart, with their failure streaks, once they failed again")
    void testAfterFailureKeepsElementsApart() {
        // Given
        Chunk<String> chunk = new Chunk<>(List.of(entry("a", 1), entry("b", 0)));

        // When
        Chunk<String> retried = chunk.afterFailure(5).retried();
        Chunk<String> retriedApart = chunk.apart().afterFailure(5).retried();

        // Then
        assertThat(retried.isApart()).isFalse();
        assertThat(retriedApart.isApart()).isTrue();
        assertThat(retriedApart.elements()).containsExactly("a", "b");
        assertThat(retriedApart.entries()).extracting(Entry::streak).containsExactly(2, 1);
    }

    @Test
    @DisplayName("Counts one more failure for each element, keeping it for a retry below the limit")
    void testAfterFailureCountsOneMoreFailure() {
        // Given: two elements that failed once, and one that never did
        Chunk<String> chunk = new Chunk<>(List.of(entry("a", 1), entry("b", 1), entry("c", 0)));

        // When
        Chunk.AfterFailure<String> outcome = chunk.afterFailure(5);

        // Then
        assertThat(outcome.givenUp().elements()).isEmpty();
        assertThat(outcome.retried().elements()).containsExactly("a", "b", "c");
        assertThat(outcome.retried().entries()).extracting(Entry::streak).containsExactly(2, 2, 1);
        assertThat(outcome.highestStreak()).isEqualTo(2);
    }

    @Test
    @DisplayName("Gives up on the elements reaching the maximum number of consecutive failures")
    void testAfterFailureGivesUpAtTheLimit() {
        // Given: an element that failed twice, and one that failed once
        Chunk<String> chunk = new Chunk<>(List.of(entry("a", 2), entry("b", 1)));

        // When: at most three failures in a row
        Chunk.AfterFailure<String> outcome = chunk.afterFailure(3);

        // Then: the first reached it, the other is retried with its own streak
        assertThat(outcome.givenUp().elements()).containsExactly("a");
        assertThat(outcome.retried().elements()).containsExactly("b");
        assertThat(outcome.retried().entries()).extracting(Entry::streak).containsExactly(2);
        assertThat(outcome.highestStreak()).isEqualTo(2);
        assertThatThrownBy(() -> outcome.givenUp().elements().add("c"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    @DisplayName("Never gives up on an element while the maximum is not positive")
    void testAfterFailureWithoutLimit() {
        // Given: an element that failed a thousand times
        Chunk<String> chunk = new Chunk<>(List.of(entry("a", 1000)));

        // When
        Chunk.AfterFailure<String> outcome = chunk.afterFailure(0);

        // Then
        assertThat(outcome.givenUp().elements()).isEmpty();
        assertThat(outcome.retried().entries()).extracting(Entry::streak).containsExactly(1_001);
        assertThat(outcome.highestStreak()).isEqualTo(1_001);
    }

    @Test
    @DisplayName("Reports no streak once every element is given up on")
    void testAfterFailureGivingUpOnEveryElement() {
        // Given
        Chunk<String> chunk = new Chunk<>(List.of(entry("a", 0), entry("b", 0)));

        // When: a single failure is one too many
        Chunk.AfterFailure<String> outcome = chunk.afterFailure(1);

        // Then
        assertThat(outcome.givenUp().elements()).containsExactly("a", "b");
        assertThat(outcome.retried().size()).isZero();
        assertThat(outcome.highestStreak()).isZero();
    }

}
