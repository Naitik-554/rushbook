package com.rushbook.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.rushbook.data.IdGenerator;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Unit spec for the envelope the outbox stores (design doc §12.3). The INSERT is covered by the services' ITs. */
class OutboxWriterTest {

    final OutboxDao dao = mock(OutboxDao.class);
    final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule());
    final OutboxWriter writer = new OutboxWriter(dao, new IdGenerator(), json);

    @Test
    void append_writesEnvelopeWithCallerTopicAggregateAndPayload() throws Exception {
        UUID aggregate = UUID.randomUUID();
        Instant at = Instant.parse("2026-12-21T10:00:00Z");

        UUID eventId = writer.append("thing.events", "Thing", aggregate, "ThingHappened", 2, Map.of("k", "v"), at);

        ArgumentCaptor<String> envelope = ArgumentCaptor.forClass(String.class);
        verify(dao).insert(eq(eventId), eq("Thing"), eq(aggregate), eq("ThingHappened"), eq(2), eq("thing.events"),
                envelope.capture(), eq(at));
        JsonNode node = json.readTree(envelope.getValue());
        assertThat(node.get("eventId").asText()).isEqualTo(eventId.toString());
        assertThat(node.get("type").asText()).isEqualTo("ThingHappened");
        assertThat(node.get("version").asInt()).isEqualTo(2);
        assertThat(node.get("aggregateType").asText()).isEqualTo("Thing");
        assertThat(node.get("aggregateId").asText()).isEqualTo(aggregate.toString());
        assertThat(node.get("payload").get("k").asText()).isEqualTo("v");
    }

    @Test
    void append_eachCall_getsNewEventId() {
        UUID first = writer.append("t", "A", UUID.randomUUID(), "E", 1, Map.of(), Instant.now());
        UUID second = writer.append("t", "A", UUID.randomUUID(), "E", 1, Map.of(), Instant.now());

        assertThat(second).isNotEqualTo(first);
        verify(dao, org.mockito.Mockito.times(2))
                .insert(any(), anyString(), any(), anyString(), anyInt(), anyString(), anyString(), any());
    }
}
