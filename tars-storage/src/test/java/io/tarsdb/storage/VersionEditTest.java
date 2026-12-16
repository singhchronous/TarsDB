package io.tarsdb.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.DecodeException;
import java.util.List;
import java.util.OptionalLong;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.junit.jupiter.api.Test;

/** Manifest edits encode and decode exactly, and versions apply them by the rules (design 6.8). */
class VersionEditTest {

    private static InternalKey key(String user, long sequence) {
        return new InternalKey(Bytes.ofUtf8(user), sequence, ValueType.PUT);
    }

    private static FileMeta file(long number) {
        return new FileMeta(number, 100 + number, key("a", number), key("z", number));
    }

    @Provide
    Arbitrary<VersionEdit> edits() {
        Arbitrary<OptionalLong> counter = Arbitraries.longs()
                .greaterOrEqual(0)
                .injectNull(0.3)
                .map(n -> n == null ? OptionalLong.empty() : OptionalLong.of(n));
        Arbitrary<VersionEdit.DeletedFile> deleted = Combinators.combine(
                        Arbitraries.integers().between(0, Version.LEVELS - 1),
                        Arbitraries.longs().greaterOrEqual(1))
                .as(VersionEdit.DeletedFile::new);
        Arbitrary<VersionEdit.AddedFile> added = Combinators.combine(
                        Arbitraries.integers().between(0, Version.LEVELS - 1),
                        Arbitraries.longs().greaterOrEqual(1),
                        Arbitraries.longs().greaterOrEqual(0),
                        TestEntries.entries(),
                        TestEntries.entries())
                .as((level, number, size, smallest, largest) ->
                        new VersionEdit.AddedFile(level, new FileMeta(number, size, smallest.key(), largest.key())));
        return Combinators.combine(
                        counter,
                        counter,
                        counter,
                        deleted.list().ofMaxSize(5),
                        added.list().ofMaxSize(5))
                .as(VersionEdit::new);
    }

    @Property
    void encodeThenDecodeReturnsTheEdit(@ForAll("edits") VersionEdit edit) {
        assertEquals(edit, VersionEdit.decode(edit.encode()));
    }

    @Test
    void unknownTagIsRefused() {
        assertThrows(DecodeException.class, () -> VersionEdit.decode(new byte[] {9, 1}));
    }

    @Test
    void levelZeroIsNewestFirstAndSnapshotRebuildsTheVersion() {
        Version version = Version.empty()
                .apply(new VersionEdit(
                        OptionalLong.of(3),
                        OptionalLong.of(10),
                        OptionalLong.of(42),
                        List.of(),
                        List.of(new VersionEdit.AddedFile(0, file(4)), new VersionEdit.AddedFile(0, file(7)))));
        assertEquals(List.of(file(7), file(4)), version.files(0));
        assertEquals(version, Version.empty().apply(version.snapshot()));
        assertEquals(
                version,
                Version.empty().apply(VersionEdit.decode(version.snapshot().encode())));
    }

    @Test
    void impossibleEditsAreRefused() {
        Version version = Version.empty()
                .apply(new VersionEdit(
                        OptionalLong.empty(),
                        OptionalLong.of(10),
                        OptionalLong.empty(),
                        List.of(),
                        List.of(new VersionEdit.AddedFile(0, file(4)))));
        VersionEdit deleteMissing = new VersionEdit(
                OptionalLong.empty(),
                OptionalLong.empty(),
                OptionalLong.empty(),
                List.of(new VersionEdit.DeletedFile(0, 5)),
                List.of());
        VersionEdit addTwice = new VersionEdit(
                OptionalLong.empty(),
                OptionalLong.empty(),
                OptionalLong.empty(),
                List.of(),
                List.of(new VersionEdit.AddedFile(1, file(4))));
        VersionEdit backwards =
                new VersionEdit(OptionalLong.empty(), OptionalLong.of(9), OptionalLong.empty(), List.of(), List.of());
        VersionEdit numberTooHigh = new VersionEdit(
                OptionalLong.empty(),
                OptionalLong.empty(),
                OptionalLong.empty(),
                List.of(),
                List.of(new VersionEdit.AddedFile(0, file(10))));
        assertThrows(IllegalArgumentException.class, () -> version.apply(deleteMissing));
        assertThrows(IllegalArgumentException.class, () -> version.apply(addTwice));
        assertThrows(IllegalArgumentException.class, () -> version.apply(backwards));
        assertThrows(IllegalArgumentException.class, () -> version.apply(numberTooHigh));
    }
}
