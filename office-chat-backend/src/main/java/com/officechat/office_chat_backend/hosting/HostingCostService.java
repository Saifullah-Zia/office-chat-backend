package com.officechat.office_chat_backend.hosting;

import com.officechat.office_chat_backend.common.ApiException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.*;

/**
 * What the Railway workspace (this app, the HRM, anything else in it) costs this month, from Railway's public API.
 * Needs RAILWAY_API_TOKEN (a workspace token); RAILWAY_WORKSPACE_ID is optional. Read-only: the API is only queried.
 *
 * Railway reports usage in its own units (memory in GB-minutes, CPU in vCPU-minutes, network in GB, volumes in
 * GB-minutes); the cost is those times its published prices, which are settings here in case they change.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class HostingCostService {

    private static final String MEMORY = "MEMORY_USAGE_GB";
    private static final String CPU = "CPU_USAGE";
    private static final String EGRESS = "NETWORK_TX_GB";
    private static final String VOLUME = "DISK_USAGE_GB";
    private static final String MEASUREMENTS = "[" + MEMORY + ", " + CPU + ", " + EGRESS + ", " + VOLUME + "]";
    private static final Duration CACHE = Duration.ofMinutes(10);

    private final ObjectMapper objectMapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    @Value("${app.railway.api-token:}")
    private String token;
    @Value("${app.railway.workspace-id:}")
    private String workspaceId;
    @Value("${app.railway.api-url:https://backboard.railway.com/graphql/v2}")
    private String apiUrl;

    // USD, from railway.com/pricing (also shown on the workspace's Usage page).
    @Value("${app.railway.price.memory-gb-minute:0.000231}")
    private double memoryPrice;
    @Value("${app.railway.price.vcpu-minute:0.000463}")
    private double cpuPrice;
    @Value("${app.railway.price.egress-gb:0.05}")
    private double egressPrice;
    @Value("${app.railway.price.volume-gb-minute:0.00000347}")
    private double volumePrice;

    private volatile Report cached;

    public record Usage(double memoryGbMinutes, double vcpuMinutes, double egressGb, double volumeGbMinutes,
                        double memoryCost, double cpuCost, double egressCost, double volumeCost, double total) {}

    public record ServiceCost(String id, String name, Usage soFar) {}

    public record ProjectCost(String id, String name, List<ServiceCost> services, Usage soFar, double estimatedMonth) {}

    public record Prices(double memoryGbMinute, double vcpuMinute, double egressGb, double volumeGbMinute) {}

    /** configured=false: the page explains how to connect Railway; everything else is empty then. */
    public record Report(boolean configured, String workspace, String plan, double planFee,
                         Instant periodStart, Instant periodEnd, Double railwayCurrentUsage,
                         List<ProjectCost> projects, double usedSoFar, double estimatedMonth, double estimatedBill,
                         List<String> tips, Prices prices, Instant fetchedAt) {}

    public Report report(boolean refresh) {
        if (blank(token)) return notConfigured();
        Report c = cached;
        // A forced refresh still waits a minute between calls: Railway rate-limits its API.
        Duration maxAge = refresh ? Duration.ofMinutes(1) : CACHE;
        if (c != null && c.fetchedAt().plus(maxAge).isAfter(Instant.now())) return c;
        synchronized (this) {
            c = cached;
            if (c != null && c.fetchedAt().plus(maxAge).isAfter(Instant.now())) return c;
            try {
                cached = fetch();
                return cached;
            } catch (ApiException e) {
                throw e;
            } catch (Exception e) {
                log.warn("Railway cost lookup failed: {}", e.getMessage());
                throw new ApiException(HttpStatus.BAD_GATEWAY, "Couldn't reach Railway: " + e.getMessage());
            }
        }
    }

    private Report notConfigured() {
        return new Report(false, null, null, 0, null, null, null, List.of(), 0, 0, 0, List.of(), prices(), Instant.now());
    }

    private Prices prices() {
        return new Prices(memoryPrice, cpuPrice, egressPrice, volumePrice);
    }

    private Report fetch() throws Exception {
        String ws = blank(workspaceId) ? findWorkspaceId() : workspaceId.trim();

        JsonNode w = query("query($w: String!) { workspace(workspaceId: $w) { name plan projects { edges { node { id name "
                + "services { edges { node { id name } } } } } } } }", Map.of("w", ws)).path("workspace");
        String plan = w.path("plan").asString("HOBBY");

        // Billing details may be outside the token's reach; the page then uses the calendar month.
        Instant start = null, end = null;
        Double railwayUsage = null;
        try {
            JsonNode cust = query("query($w: String!) { workspace(workspaceId: $w) { customer { currentUsage billingPeriod { start end } } } }",
                    Map.of("w", ws)).path("workspace").path("customer");
            if (cust.path("billingPeriod").has("start")) {
                start = Instant.parse(cust.path("billingPeriod").path("start").asString());
                end = Instant.parse(cust.path("billingPeriod").path("end").asString());
            }
            if (cust.has("currentUsage")) railwayUsage = cust.path("currentUsage").asDouble();
        } catch (Exception e) {
            log.info("Railway billing period not available to this token: {}", e.getMessage());
        }
        if (start == null) {
            ZonedDateTime month = ZonedDateTime.now(ZoneOffset.UTC).withDayOfMonth(1).toLocalDate().atStartOfDay(ZoneOffset.UTC);
            start = month.toInstant();
            end = month.plusMonths(1).toInstant();
        }

        JsonNode u = query("query($w: String!, $s: DateTime!, $e: DateTime!) { "
                + "usage(workspaceId: $w, measurements: " + MEASUREMENTS + ", groupBy: [PROJECT_ID, SERVICE_ID], startDate: $s, endDate: $e) "
                + "{ measurement value tags { projectId serviceId } } "
                + "estimatedUsage(workspaceId: $w, measurements: " + MEASUREMENTS + ") { measurement estimatedValue projectId } }",
                Map.of("w", ws, "s", start.toString(), "e", Instant.now().toString()));

        return build(w, plan, start, end, railwayUsage, u.path("usage"), u.path("estimatedUsage"));
    }

    /** Pure: turns Railway's answers into the report (tested without the network). */
    Report build(JsonNode workspace, String plan, Instant start, Instant end, Double railwayUsage, JsonNode usage, JsonNode estimated) {
        Map<String, String> projectNames = new LinkedHashMap<>();
        Map<String, String> serviceNames = new HashMap<>();
        for (JsonNode p : workspace.path("projects").path("edges")) {
            JsonNode node = p.path("node");
            projectNames.put(node.path("id").asString(), node.path("name").asString());
            for (JsonNode s : node.path("services").path("edges")) {
                serviceNames.put(s.path("node").path("id").asString(), s.path("node").path("name").asString());
            }
        }

        // project -> service -> measurement -> value
        Map<String, Map<String, Map<String, Double>>> raw = new LinkedHashMap<>();
        for (JsonNode row : usage) {
            String project = row.path("tags").path("projectId").asString("");
            String service = row.path("tags").path("serviceId").asString("");
            raw.computeIfAbsent(project, k -> new LinkedHashMap<>()).computeIfAbsent(service, k -> new HashMap<>())
                    .merge(row.path("measurement").asString(), row.path("value").asDouble(), Double::sum);
        }
        Map<String, Map<String, Double>> estimates = new HashMap<>();
        for (JsonNode row : estimated) {
            estimates.computeIfAbsent(row.path("projectId").asString(""), k -> new HashMap<>())
                    .merge(row.path("measurement").asString(), row.path("estimatedValue").asDouble(), Double::sum);
        }

        Set<String> projectIds = new LinkedHashSet<>(projectNames.keySet());
        projectIds.addAll(raw.keySet());
        projectIds.addAll(estimates.keySet());
        projectIds.remove("");

        List<ProjectCost> projects = new ArrayList<>();
        for (String pid : projectIds) {
            List<ServiceCost> services = new ArrayList<>();
            Map<String, Double> projectTotals = new HashMap<>();
            for (var e : raw.getOrDefault(pid, Map.of()).entrySet()) {
                String sid = e.getKey();
                String name = sid.isEmpty() ? "Volumes and other" : serviceNames.getOrDefault(sid, "Removed service");
                services.add(new ServiceCost(sid, name, usage(e.getValue())));
                e.getValue().forEach((m, v) -> projectTotals.merge(m, v, Double::sum));
            }
            services.sort(Comparator.comparingDouble((ServiceCost s) -> s.soFar().total()).reversed());
            Usage soFar = usage(projectTotals);
            Map<String, Double> est = estimates.get(pid);
            double month = est == null ? soFar.total() : Math.max(usage(est).total(), soFar.total());
            String name = projectNames.getOrDefault(pid, "Deleted project");
            if (soFar.total() < 0.0005 && month < 0.0005 && !projectNames.containsKey(pid)) continue;
            projects.add(new ProjectCost(pid, name, services, soFar, round(month)));
        }
        projects.sort(Comparator.comparingDouble(ProjectCost::estimatedMonth).reversed());

        double used = round(projects.stream().mapToDouble(p -> p.soFar().total()).sum());
        double estimate = round(projects.stream().mapToDouble(ProjectCost::estimatedMonth).sum());
        double fee = planFee(plan);
        double bill = round(Math.max(fee, estimate));
        return new Report(true, workspace.path("name").asString(null), plan, fee, start, end, railwayUsage,
                projects, used, estimate, bill, tips(plan, fee, estimate, projects), prices(), Instant.now());
    }

    private Usage usage(Map<String, Double> m) {
        double mem = m.getOrDefault(MEMORY, 0.0), cpu = m.getOrDefault(CPU, 0.0);
        double egress = m.getOrDefault(EGRESS, 0.0), vol = m.getOrDefault(VOLUME, 0.0);
        double memC = mem * memoryPrice, cpuC = cpu * cpuPrice, egrC = egress * egressPrice, volC = vol * volumePrice;
        return new Usage(round(mem), round(cpu), round(egress), round(vol),
                round(memC), round(cpuC), round(egrC), round(volC), round(memC + cpuC + egrC + volC));
    }

    /** The plan's monthly fee, which also covers that much usage. */
    static double planFee(String plan) {
        return switch (plan == null ? "" : plan) {
            case "PRO" -> 20;
            case "HOBBY" -> 5;
            default -> 0;
        };
    }

    /** Plain advice from the numbers. */
    List<String> tips(String plan, double fee, double estimate, List<ProjectCost> projects) {
        List<String> tips = new ArrayList<>();
        String planName = plan == null ? "current" : plan.charAt(0) + plan.substring(1).toLowerCase();
        if (fee > 0 && estimate <= fee) {
            tips.add(String.format("Usage this month is estimated at $%.2f, inside the $%.0f the %s plan includes, so the bill should be just the $%.0f plan fee. Saving more usage won't lower it.",
                    estimate, fee, planName, fee));
        } else if (fee > 0) {
            tips.add(String.format("Usage is estimated at $%.2f this month: $%.2f more than the $%.0f the %s plan includes, which is added to the bill.",
                    estimate, estimate - fee, fee, planName));
        }

        double mem = 0, total = 0, egress = 0, vol = 0;
        ServiceCost biggest = null;
        String biggestProject = null;
        for (ProjectCost p : projects) {
            mem += p.soFar().memoryCost();
            egress += p.soFar().egressCost();
            vol += p.soFar().volumeCost();
            total += p.soFar().total();
            for (ServiceCost s : p.services()) {
                if (biggest == null || s.soFar().memoryCost() > biggest.soFar().memoryCost()) {
                    biggest = s;
                    biggestProject = p.name();
                }
            }
        }
        if (total > 0.01 && mem / total >= 0.5 && biggest != null) {
            tips.add(String.format("Memory is %d%% of the cost. The biggest user is %s (%s); its Metrics tab in Railway shows how much it really needs. Every 100 MB less saves about $1 a month.",
                    Math.round(100 * mem / total), biggest.name(), biggestProject));
        }
        for (ProjectCost p : projects) {
            if (p.estimatedMonth() >= 0.5 && p.services().size() > 1) {
                ServiceCost idle = p.services().stream()
                        .filter(s -> !s.id().isEmpty() && s.soFar().cpuCost() < 0.001 && s.soFar().memoryCost() > 0.05)
                        .findFirst().orElse(null);
                if (idle != null) {
                    tips.add(String.format("%s in %s uses memory but almost no CPU. If it isn't needed, removing it (or turning on Serverless in its settings) saves about $%.2f a month.",
                            idle.name(), p.name(), idle.soFar().memoryCost() * monthFactor(projects)));
                }
            }
        }
        if (egress >= 0.5) {
            tips.add(String.format("Outbound data has cost $%.2f so far. Sending files straight from Cloudflare R2 (where downloads are free) would remove most of it.", egress));
        }
        if (vol >= 0.5) {
            tips.add(String.format("Volumes have cost $%.2f so far. Old uploads now live in R2, so a volume holding only copies could be made smaller.", vol));
        }
        return tips;
    }

    /** How much of the month has passed, to project a saving to the whole month. */
    private static double monthFactor(List<ProjectCost> projects) {
        double sofar = projects.stream().mapToDouble(p -> p.soFar().total()).sum();
        double month = projects.stream().mapToDouble(ProjectCost::estimatedMonth).sum();
        return sofar > 0 && month > sofar ? month / sofar : 1;
    }

    /** RAILWAY_WORKSPACE_ID is optional: the token knows its workspace, and so does this service's own project. */
    private String findWorkspaceId() throws Exception {
        try {
            JsonNode ws = query("{ apiToken { workspaces { id } } }", Map.of()).path("apiToken").path("workspaces");
            if (ws.size() > 0) return ws.get(0).path("id").asString();
        } catch (ApiException e) {
            throw e;
        } catch (Exception ignored) {
            // Older or account tokens: try the next way.
        }
        try {
            JsonNode ws = query("{ me { workspaces { id } } }", Map.of()).path("me").path("workspaces");
            if (ws.size() > 0) return ws.get(0).path("id").asString();
        } catch (ApiException e) {
            throw e;
        } catch (Exception ignored) {
            // A workspace token can't read "me".
        }
        String project = System.getenv("RAILWAY_PROJECT_ID"); // set by Railway in every service
        if (!blank(project)) {
            try {
                String id = query("query($p: String!) { project(id: $p) { workspaceId } }", Map.of("p", project))
                        .path("project").path("workspaceId").asString("");
                if (!id.isBlank()) return id;
            } catch (ApiException e) {
                throw e;
            } catch (Exception ignored) {
                // fall through to the message below
            }
        }
        throw new ApiException(HttpStatus.BAD_REQUEST, "Railway didn't say which workspace this token is for. Create the token for your workspace (not \"No workspace\").");
    }

    private JsonNode query(String q, Map<String, Object> variables) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of("query", q, "variables", variables));
        HttpRequest req = HttpRequest.newBuilder(URI.create(apiUrl))
                .timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + token.trim())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() == 401 || res.statusCode() == 403) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "Railway refused the token. Check RAILWAY_API_TOKEN.");
        }
        if (res.statusCode() == 429) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "Railway is limiting requests. Try again in a minute.");
        }
        JsonNode json = objectMapper.readTree(res.body());
        JsonNode errors = json.path("errors");
        if (errors.isArray() && errors.size() > 0) {
            String msg = errors.get(0).path("message").asString("unknown error");
            if (msg.toLowerCase().contains("not authorized")) {
                throw new ApiException(HttpStatus.BAD_GATEWAY, "The Railway token can't see this workspace. Create it for the right workspace, and check RAILWAY_WORKSPACE_ID.");
            }
            throw new IllegalStateException(msg);
        }
        if (res.statusCode() >= 400) throw new IllegalStateException("HTTP " + res.statusCode());
        return json.path("data");
    }

    private static double round(double v) {
        return Math.round(v * 10000) / 10000.0;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
