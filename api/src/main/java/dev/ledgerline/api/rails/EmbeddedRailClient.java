package dev.ledgerline.api.rails;

import dev.ledgerline.api.processor.ProcessorClient.SettlementFile;
import dev.ledgerline.api.processor.ProcessorClientException;
import dev.ledgerline.api.processor.ProcessorTransactions;
import dev.ledgerline.api.processor.SettlementCsvParser;
import dev.ledgerline.sim.ProcessorEngine.Delivery;
import dev.ledgerline.sim.rail.RailEngine;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Objects;
import java.util.Optional;

/** The in-process adapter: the rail engine runs inside the API, on the API's clock. */
public final class EmbeddedRailClient implements RailClient {

    private final RailEngine engine;

    public EmbeddedRailClient(RailEngine engine) {
        this.engine = Objects.requireNonNull(engine, "engine");
    }

    @Override
    public CreateOutcome create(RailRequest request, String idempotencyKey) {
        ProcessorTransactions.ensureNoTransaction();
        RailEngine.Result result;
        try {
            result = engine.create(new RailEngine.CreateRequest(idempotencyKey, request.payerHandle(),
                    request.amountMinor(), request.currency(), request.memo(), request.expiresAt(),
                    request.moneyRequestId(), request.merchantId()));
        } catch (IllegalArgumentException invalid) {
            return new CreateOutcome.Rejected("invalid_request");
        }
        return result.delivery() == Delivery.DELIVERED
                ? new CreateOutcome.Recorded(status(result.request()))
                : new CreateOutcome.Unknown(errorClass(result.delivery()));
    }

    @Override
    public Optional<RailStatus> lookup(String idempotencyKey) {
        ProcessorTransactions.ensureNoTransaction();
        return engine.byIdempotencyKey(idempotencyKey).map(EmbeddedRailClient::status);
    }

    @Override
    public CancelOutcome cancel(String railRef) {
        ProcessorTransactions.ensureNoTransaction();
        Optional<RailEngine.Result> answer = engine.cancel(railRef);
        if (answer.isEmpty()) {
            return new CancelOutcome.NotFound();
        }
        RailEngine.Result result = answer.get();
        if (result.delivery() != Delivery.DELIVERED) {
            return new CancelOutcome.Unknown(errorClass(result.delivery()));
        }
        RailStatus status = status(result.request());
        return result.applied() ? new CancelOutcome.Cancelled(status) : new CancelOutcome.Closed(status);
    }

    @Override
    public SettlementFile settlement(LocalDate businessDateUtc) {
        ProcessorTransactions.ensureNoTransaction();
        return parse(businessDateUtc, engine.settlementCsv(businessDateUtc).getBytes(StandardCharsets.UTF_8));
    }

    /** Both adapters read the file with the parser the card file uses. */
    static SettlementFile parse(LocalDate businessDateUtc, byte[] raw) {
        try {
            return SettlementCsvParser.parse(businessDateUtc, raw);
        } catch (ProcessorClientException malformed) {
            throw new RailClientException(malformed.errorClass(), malformed.getMessage(), malformed);
        }
    }

    /** The payer's side of the same engine; a separate object, so this client can't act as the payer. */
    static SimulatedPayer payer(RailEngine engine) {
        return new SimulatedPayer() {
            @Override
            public Optional<Answer> accept(String railRef) {
                return engine.accept(railRef).map(this::answer);
            }

            @Override
            public Optional<Answer> decline(String railRef) {
                return engine.decline(railRef).map(this::answer);
            }

            private Answer answer(RailEngine.Result result) {
                return new Answer(status(result.request()), result.applied());
            }
        };
    }

    private static RailStatus status(RailEngine.MoneyRequest request) {
        return new RailStatus(request.railRef(), State.valueOf(request.status().name()), request.declineCode(),
                request.resolvedAt());
    }

    private static String errorClass(Delivery delivery) {
        return delivery == Delivery.TIMED_OUT ? "timeout" : "server_error";
    }
}
