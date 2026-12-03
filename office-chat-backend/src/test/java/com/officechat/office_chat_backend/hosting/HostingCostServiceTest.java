package com.officechat.office_chat_backend.hosting;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class HostingCostServiceTest {

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HostingCostService service = new HostingCostService(json);

    @BeforeEach
    void prices() {
        ReflectionTestUtils.setField(service, "memoryPrice", 0.000231);
        ReflectionTestUtils.setField(service, "cpuPrice", 0.000463);
        ReflectionTestUtils.setField(service, "egressPrice", 0.05);
        ReflectionTestUtils.setField(service, "volumePrice", 0.00000347);
    }

    private JsonNode read(String s) {
        return json.readTree(s.replace('\'', '"'));
    }

    private final JsonNode workspace = read("""
            {'name': 'Saif', 'projects': {'edges': [
              {'node': {'id': 'p1', 'name': 'office-chat', 'services': {'edges': [
                {'node': {'id': 's1', 'name': 'office-chat-backend'}}, {'node': {'id': 's2', 'name': 'Postgres'}}]}}},
              {'node': {'id': 'p2', 'name': 'hrm', 'services': {'edges': [{'node': {'id': 's3', 'name': 'hrm-api'}}]}}}]}}
            """);

    @Test
    void matchesTheRailwayUsagePage() {
        // The numbers from the project's Usage page: memory 2450.34 GB-min = $0.5672, CPU 9.82 = $0.0045 ...
        JsonNode usage = read("""
                [{'measurement': 'MEMORY_USAGE_GB', 'value': 2000.34, 'tags': {'projectId': 'p1', 'serviceId': 's1'}},
                 {'measurement': 'MEMORY_USAGE_GB', 'value': 450.0, 'tags': {'projectId': 'p1', 'serviceId': 's2'}},
                 {'measurement': 'CPU_USAGE', 'value': 9.82, 'tags': {'projectId': 'p1', 'serviceId': 's1'}},
                 {'measurement': 'NETWORK_TX_GB', 'value': 0.008, 'tags': {'projectId': 'p1', 'serviceId': 's1'}},
                 {'measurement': 'DISK_USAGE_GB', 'value': 1377.26, 'tags': {'projectId': 'p1', 'serviceId': 's2'}},
                 {'measurement': 'MEMORY_USAGE_GB', 'value': 1000, 'tags': {'projectId': 'p2', 'serviceId': 's3'}}]
                """);
        JsonNode estimated = read("""
                [{'measurement': 'MEMORY_USAGE_GB', 'estimatedValue': 20000, 'projectId': 'p1'},
                 {'measurement': 'CPU_USAGE', 'estimatedValue': 100, 'projectId': 'p1'},
                 {'measurement': 'MEMORY_USAGE_GB', 'estimatedValue': 8000, 'projectId': 'p2'}]
                """);
        var r = service.build(workspace, "HOBBY", Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2027-01-01T00:00:00Z"), 0.8, usage, estimated);

        assertTrue(r.configured());
        assertEquals(2, r.projects().size());
        var chat = r.projects().get(0);
        assertEquals("office-chat", chat.name());
        assertEquals(0.5660, chat.soFar().memoryCost(), 0.001);
        assertEquals(0.0045, chat.soFar().cpuCost(), 0.0001);
        assertEquals(0.0048, chat.soFar().volumeCost(), 0.0001);
        assertEquals("office-chat-backend", chat.services().get(0).name()); // biggest first
        assertEquals(20000 * 0.000231 + 100 * 0.000463, chat.estimatedMonth(), 0.001);

        assertEquals("hrm", r.projects().get(1).name());
        assertEquals(8000 * 0.000231, r.projects().get(1).estimatedMonth(), 0.001);
        assertEquals(5.0, r.planFee());
        assertEquals(Math.max(5, r.estimatedMonth()), r.estimatedBill(), 0.0001);
        assertFalse(r.tips().isEmpty());
        assertTrue(r.tips().get(0).contains("Hobby plan includes"), r.tips().get(0));
        assertTrue(r.tips().stream().anyMatch(t -> t.startsWith("Memory is")));
    }

    @Test
    void overTheIncludedUsageSaysByHowMuch() {
        JsonNode estimated = read("[{'measurement': 'MEMORY_USAGE_GB', 'estimatedValue': 40000, 'projectId': 'p1'}]");
        var r = service.build(workspace, "HOBBY", Instant.now(), Instant.now(), null, read("[]"), estimated);
        assertEquals(9.24, r.estimatedMonth(), 0.01);
        assertEquals(9.24, r.estimatedBill(), 0.01);
        assertTrue(r.tips().get(0).contains("more than the $5"), r.tips().get(0));
    }

    @Test
    void withoutATokenThePageExplainsSetup() {
        ReflectionTestUtils.setField(service, "token", "");
        assertFalse(service.report(false).configured());
    }
}
