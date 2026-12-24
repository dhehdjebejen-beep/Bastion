package dev.bastionac.replay;

import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.IntFunction;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;

/** Deep snapshot of all player slots, including equipment and offhand. */
final class ReplayInventory<T> {
    private final List<T> saved;
    private final int selected;
    private final UnaryOperator<T> copy;

    ReplayInventory(int size, int selected, IntFunction<T> get, UnaryOperator<T> copy) {
        this.saved = IntStream.range(0, size).mapToObj(get).map(copy).toList();
        this.selected = selected;
        this.copy = copy;
    }

    int selected() { return selected; }

    void restore(IntFunction<T> current, BiPredicate<T, T> equal, BiConsumer<Integer, T> send) {
        for (int i = 0; i < saved.size(); i++) {
            T stack = current.apply(i);
            send.accept(i, equal.test(saved.get(i), stack) ? saved.get(i) : copy.apply(stack));
        }
    }
}
