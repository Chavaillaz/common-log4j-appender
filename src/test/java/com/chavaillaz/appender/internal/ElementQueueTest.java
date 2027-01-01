package com.chavaillaz.appender.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.chavaillaz.appender.internal.Chunk.Entry;

@DisplayName("Element queue")
class ElementQueueTest {

    private static Entry<String> entry(String element, int streak) {
        return new Entry<>(element, element.length(), streak, 0);
    }

    private static List<Entry<String>> neverFailed(String... elements) {
        return Stream.of(elements).map(element -> entry(element, 0)).toList();
    }

    private static ElementQueue<String> queueOf(List<Entry<String>> entries) {
        ElementQueue<String> queue = new ElementQueue<>(4);
        queue.append(entries);
        return queue;
    }

    private static Chunk<String> take(ElementQueue<String> queue, int maxCount, long maxBytes) {
        return queue.take(entry -> true, maxCount, maxBytes);
    }

    @Test
    @DisplayName("Puts what failed before every newer element, with the streaks of its elements")
    void testPrependedElementsComeFirstWithTheirStreaks() {
        // Given
        ElementQueue<String> queue = queueOf(neverFailed("c"));

        // When
        queue.prepend(new Chunk<>(List.of(entry("a", 2), entry("bb", 2))));

        // Then
        assertThat(queue.size()).isEqualTo(3);
        assertThat(queue.bytes()).isEqualTo(4);
        assertThat(queue.takeAll().entries()).containsExactly(entry("a", 2), entry("bb", 2), entry("c", 0));
        assertThat(queue.isEmpty()).isTrue();
        assertThat(queue.bytes()).isZero();
    }

    @Test
    @DisplayName("Takes one request at a time within its limits, the elements it leaves keeping their size")
    void testTakeCutsWithinTheLimits() {
        // Given: elements weighing 4, 3, 2 and 1 bytes
        ElementQueue<String> queue = queueOf(neverFailed("aaaa", "bbb", "cc", "d"));

        // When / Then: at most 6 bytes, then at most two elements
        assertThat(take(queue, 0, 6).elements()).containsExactly("aaaa");
        assertThat(queue.bytes()).isEqualTo(6);
        assertThat(take(queue, 2, 0).elements()).containsExactly("bbb", "cc");
        assertThat(queue.bytes()).isEqualTo(1);
    }

    @Test
    @DisplayName("Takes an element heavier than the limit alone")
    void testTakeTakesATooHeavyElementAlone() {
        // Given
        ElementQueue<String> queue = queueOf(neverFailed("aaaa", "b"));

        // When / Then
        assertThat(take(queue, 0, 2).elements()).containsExactly("aaaa");
        assertThat(take(queue, 0, 2).elements()).containsExactly("b");
        assertThat(take(queue, 0, 2).size()).isZero();
    }

    @Test
    @DisplayName("Hands over the elements whose delay is over, keeping the others in their order")
    void testTakesWhatIsDue() {
        // Given: readings around the overflow of System.nanoTime(), which can return any value
        long now = Long.MAX_VALUE;
        ElementQueue<String> queue = queueOf(List.of(
                entry("a", 2).heldUntil(now - 1), entry("bb", 1).heldUntil(now + 2), entry("ccc", 1).heldUntil(now + 1),
                entry("dddd", 1).heldUntil(now)));

        // When: two elements at most
        Chunk<String> due = queue.take(entry -> entry.isDue(now), 2, 0);

        // Then: the one whose delay ends right now included
        assertThat(due.elements()).containsExactly("a", "dddd");
        assertThat(queue.bytes()).isEqualTo(5);
        assertThat(queue.take(entry -> entry.isDue(now), 2, 0).size()).isZero();
        assertThat(queue.takeAll().elements()).containsExactly("bb", "ccc");
    }

    @Test
    @DisplayName("Discards the oldest elements in excess of a count, all of them below zero")
    void testTrimToCount() {
        // Given
        ElementQueue<String> queue = queueOf(neverFailed("a", "bb", "ccc"));

        // When / Then
        assertThat(queue.trim(3, Long.MAX_VALUE).size()).isZero();
        assertThat(queue.trim(2, Long.MAX_VALUE).elements()).containsExactly("a");
        assertThat(queue.bytes()).isEqualTo(5);
        assertThat(queue.trim(-1, Long.MAX_VALUE).elements()).containsExactly("bb", "ccc");
        assertThat(queue.bytes()).isZero();
    }

    @Test
    @DisplayName("Discards the oldest elements until the others fit within a size, all of them below zero")
    void testTrimToBytes() {
        // Given: 6 bytes
        ElementQueue<String> queue = queueOf(neverFailed("a", "bb", "ccc"));

        // When / Then
        assertThat(queue.trim(Integer.MAX_VALUE, 6).size()).isZero();
        assertThat(queue.trim(Integer.MAX_VALUE, 4).elements()).containsExactly("a", "bb");
        assertThat(queue.trim(Integer.MAX_VALUE, -1).elements()).containsExactly("ccc");
    }

    @Test
    @DisplayName("Never trims by size elements that weigh nothing, however little room is left")
    void testWeightlessElementsAreNotTrimmedBySize() {
        // Given: sizes not being tracked
        ElementQueue<String> queue = queueOf(List.of(new Entry<>("a", 0, 0, 0)));

        // When / Then
        assertThat(queue.trim(Integer.MAX_VALUE, -1).size()).isZero();
    }

    @Test
    @DisplayName("Discards the elements heavier than the size given wherever they are, the others keeping their streaks")
    void testDiscardsTheElementsHeavierThanASize() {
        // Given: elements weighing 3 bytes, 1, 2 and 4
        ElementQueue<String> queue = queueOf(List.of(entry("aaa", 2), entry("b", 1), entry("cc", 0), entry("dddd", 0)));

        // When / Then
        assertThat(queue.discardHeavierThan(2).elements()).containsExactly("aaa", "dddd");
        assertThat(queue.bytes()).isEqualTo(3);
        assertThat(queue.discardHeavierThan(2).size()).isZero();
        assertThat(queue.takeAll().entries()).containsExactly(entry("b", 1), entry("cc", 0));
    }

    @Test
    @DisplayName("Hands each request over as an unmodifiable list")
    void testElementsAreUnmodifiable() {
        List<String> elements = queueOf(neverFailed("a")).takeAll().elements();
        assertThatThrownBy(() -> elements.add("b")).isInstanceOf(UnsupportedOperationException.class);
    }

}
