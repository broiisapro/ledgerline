package dev.ledgerline.api.streaming;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Stores and confirms everything it isn't told to refuse. */
final class FakeBroker implements BrokerSender {

    static final int PARTITION = 2;

    final List<Message> received = new ArrayList<>();
    /** The keys of every call. */
    final List<List<String>> rounds = new ArrayList<>();
    final Set<String> refuse = new HashSet<>();
    boolean crashAfterStoring;

    @Override
    public Outcome send(List<Message> messages) {
        rounds.add(messages.stream().map(Message::key).toList());
        List<Confirmed> confirmed = new ArrayList<>();
        for (Message message : messages) {
            if (!refuse.contains(message.id())) {
                received.add(message);
                confirmed.add(new Confirmed(message, PARTITION, received.size() - 1L));
            }
        }
        if (crashAfterStoring) {
            throw new IllegalStateException("the relay died before it could record anything");
        }
        return new Outcome(confirmed, confirmed.size() == messages.size()
                ? Optional.empty()
                : Optional.of(new IllegalStateException("refused")));
    }

    List<String> receivedIds() {
        return received.stream().map(Message::id).toList();
    }

    long offsetOf(String eventId) {
        return receivedIds().indexOf(eventId);
    }
}
