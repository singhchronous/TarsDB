package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import java.io.IOException;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;

/**
 * Merges several sorted iterators into one sorted stream: a k-way merge (design 6.7).
 *
 * <p>A min-heap holds every child that still has entries, ordered by its current key. The smallest key is
 * always on top. Advancing takes the top child, moves it one step, and puts it back if it has more. With
 * {@code k} children each step costs O(log k).
 *
 * <p>Two children never hold the same internal key, because every write has its own sequence number. Ties
 * are still broken by the child's position in the list, so the order is fully determined (design 5.4).
 */
final class MergingIterator implements InternalIterator {

    private final List<InternalIterator> children;
    private final PriorityQueue<Integer> heap;

    MergingIterator(List<InternalIterator> children) {
        this.children = List.copyOf(children);
        Comparator<Integer> byKey = (a, b) -> {
            int c = this.children.get(a).key().compareTo(this.children.get(b).key());
            return c != 0 ? c : Integer.compare(a, b);
        };
        this.heap = new PriorityQueue<>(Math.max(1, children.size()), byKey);
    }

    @Override
    public boolean isValid() {
        return !heap.isEmpty();
    }

    @Override
    public InternalKey key() {
        return top().key();
    }

    @Override
    public Bytes value() {
        return top().value();
    }

    @Override
    public void seekToFirst() throws IOException {
        heap.clear();
        for (int i = 0; i < children.size(); i++) {
            children.get(i).seekToFirst();
            offer(i);
        }
    }

    @Override
    public void seek(InternalKey target) throws IOException {
        heap.clear();
        for (int i = 0; i < children.size(); i++) {
            children.get(i).seek(target);
            offer(i);
        }
    }

    @Override
    public void next() throws IOException {
        int smallest = heap.remove();
        children.get(smallest).next();
        offer(smallest);
    }

    private void offer(int child) {
        if (children.get(child).isValid()) {
            heap.add(child);
        }
    }

    private InternalIterator top() {
        Integer child = heap.peek();
        if (child == null) {
            throw new IllegalStateException("the iterator is not on an entry");
        }
        return children.get(child);
    }
}
