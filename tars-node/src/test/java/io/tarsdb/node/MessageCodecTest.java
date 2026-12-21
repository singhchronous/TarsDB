package io.tarsdb.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.DecodeException;
import io.tarsdb.raft.Entry;
import io.tarsdb.raft.Message;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

class MessageCodecTest {

    @Provide
    Arbitrary<Message> messages() {
        Arbitrary<Long> numbers = Arbitraries.longs().between(0, Long.MAX_VALUE);
        Arbitrary<Integer> ids = Arbitraries.integers().between(1, 1000);
        Arbitrary<Boolean> flags = Arbitraries.of(true, false);
        Arbitrary<Entry> entries = Combinators.combine(
                        Arbitraries.longs().between(1, Long.MAX_VALUE),
                        Arbitraries.longs().between(1, Long.MAX_VALUE),
                        Arbitraries.bytes().array(byte[].class).ofMaxSize(40))
                .as((term, index, command) -> new Entry(term, index, Bytes.copyOf(command)));
        return Arbitraries.oneOf(
                Combinators.combine(numbers, ids, numbers, numbers, flags).as(Message.RequestVote::new),
                Combinators.combine(numbers, flags, flags).as(Message.RequestVoteReply::new),
                Combinators.combine(
                                numbers, ids, numbers, numbers, entries.list().ofMaxSize(5), numbers, numbers)
                        .as(Message.AppendEntries::new),
                Combinators.combine(numbers, flags, numbers, numbers, numbers, numbers)
                        .as(Message.AppendEntriesReply::new));
    }

    @Property
    void everyMessageSurvivesARoundTrip(@ForAll("messages") Message message) {
        assertEquals(message, MessageCodec.decode(MessageCodec.encode(message)));
    }

    @Property
    void theSizeIsCountedExactly(@ForAll("messages") Message message) {
        assertEquals(MessageCodec.encodedSize(message), MessageCodec.encode(message).length);
    }

    @Property
    void everyTruncationIsRejected(@ForAll("messages") Message message) {
        byte[] bytes = MessageCodec.encode(message);
        for (int length = 0; length < bytes.length; length++) {
            byte[] cut = Arrays.copyOf(bytes, length);
            assertThrows(DecodeException.class, () -> MessageCodec.decode(cut), "cut at " + length);
        }
        byte[] longer = Arrays.copyOf(bytes, bytes.length + 1);
        assertThrows(DecodeException.class, () -> MessageCodec.decode(longer));
    }

    @Property
    void randomBytesNeverDecodeToSomethingThatThrowsAnythingElse(@ForAll byte[] bytes) {
        List<Throwable> unexpected = new ArrayList<>();
        try {
            MessageCodec.decode(bytes);
        } catch (DecodeException expected) {
            // fine
        } catch (RuntimeException e) {
            unexpected.add(e);
        }
        assertEquals(List.of(), unexpected);
    }
}
