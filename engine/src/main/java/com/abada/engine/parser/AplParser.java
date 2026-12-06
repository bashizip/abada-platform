package com.abada.engine.parser;

import com.abada.engine.bpmn.compatibility.BpmnParseResult;
import com.abada.engine.bpmn.compatibility.BpmnValidationException;
import com.abada.engine.bpmn.compatibility.BpmnValidationIssue;
import com.abada.engine.bpmn.compatibility.CompatibilityMapping;
import com.abada.engine.bpmn.compatibility.CompatibilityProfiles;
import com.abada.engine.bpmn.compatibility.CompatibilityReport;
import com.abada.engine.bpmn.compatibility.ValidationSeverity;
import com.abada.engine.core.model.CallProcessMeta;
import com.abada.engine.core.model.ToolPolicy;
import com.abada.engine.core.model.AgentRouteMeta;
import com.abada.engine.core.model.BoundaryMeta;
import com.abada.engine.core.model.DelegationMeta;
import com.abada.engine.core.model.DecisionTableMeta;
import com.abada.engine.core.model.ForEachMeta;
import com.abada.engine.core.model.LoopMeta;
import com.abada.engine.core.model.ReviewedByMeta;
import com.abada.engine.core.model.AgentWorkDescriptor;
import com.abada.engine.core.model.GatewayMeta;
import com.abada.engine.core.model.EventMeta;
import com.abada.engine.core.model.ParsedProcessDefinition;
import com.abada.engine.core.model.SequenceFlow;
import com.abada.engine.core.model.ScriptTaskMeta;
import com.abada.engine.core.model.ServiceTaskMeta;
import com.abada.engine.core.model.TaskMeta;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import org.springframework.stereotype.Component;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Runtime graph compiler for native {@code abada.io/v1} APL YAML documents.
 *
 * <p>The APL document is compiled directly into the same executable
 * {@link ParsedProcessDefinition} graph the BPMN parser produces — no XML
 * round-trip, no intermediate document. Node types map 1:1 onto the engine
 * runtime model:
 *
 * <ul>
 *   <li>{@code webhook}        → start event (the {@code flow.entry} node)</li>
 *   <li>{@code end}             → end event</li>
 *   <li>{@code agent}           → external service task on topic {@code abada:agent}</li>
 *   <li>{@code engine-task}     → external service task on the declared service topic</li>
 *   <li>{@code decision-table}  → native deterministic decision table
 *       (FIRST | UNIQUE | COLLECT, ordered {@code when}/{@code otherwise}
 *       rules with typed {@code then} outputs);</li>
 *   <li>{@code script}          → server-side script task executed inside the
 *       workflow transaction (the APL form of an embedded Java delegate)</li>
 *   <li>{@code approval-gate}   → user task with candidate-group assignment</li>
 *   <li>{@code condition}       → exclusive gateway; {@code if} rules become
 *       conditional flows and the {@code else} rule (or the last rule when no
 *       {@code else} is declared) becomes the default flow</li>
 *   <li>{@code inclusive}       → inclusive gateway: a fork when it declares
 *       {@code rules} (every matching {@code if} rule fires; an explicit
 *       {@code else} rule is the only default — zero matches without one fail
 *       loudly), a join when several upstream nodes converge on it and it
 *       continues via {@code next}</li>
 *   <li>{@code parallel}        → parallel gateway: a fork when it declares
 *       {@code branches} (one token per branch), a join when several upstream
 *       nodes converge on it and it continues via {@code next}</li>
 *   <li>{@code event-gateway}   → event-based gateway: an inline {@code events}
 *       list of ≥2 competing catch children (message-catch, timer or signal);
 *       the first child to fire advances the instance and the engine cancels
 *       every sibling wait state in the same transaction</li>
 *   <li>{@code message-catch}   → message catch event: durable subscription by
 *       message name, correlated against the instance variable
 *       {@code correlationKey} (identical to BPMN message semantics)</li>
 *   <li>{@code timer}            → duration timer catch event: durable ISO-8601
 *       job scheduled for {@code duration}</li>
 *   <li>{@code signal}           → signal catch event: durable broadcast
 *       subscription by signal name</li>
 * </ul>
 *
 * <p>Unsupported or ambiguous constructs are rejected at deployment: the
 * engine never guesses a graph from a partial APL document.
 */
@Component
public final class AplParser {

    /** The only supported APL language version. */
    public static final String LANGUAGE_VERSION = "abada.io/v1";

    /** External-task topic emitted for {@code agent} nodes (worker contract). */
    public static final String AGENT_EXTERNAL_TOPIC = "abada:agent";

    /** Default allow-list of agent LLM models deployable without extra configuration. */
    public static final String DEFAULT_ALLOWED_AGENT_MODELS =
            "gemini-3.6-flash,gemini-3.7-flash,gemini-3.8-flash,deepseek/deepseek-v4-flash,gpt-5-mini";

    public static final int MAX_DEPLOYMENT_BYTES = 10 * 1024 * 1024;

    /**
     * Canonical node types recognised by the APL parser.
     * {@code human-input} is the canonical type for human tasks; {@code approval-gate}
     * is retained as a deprecated alias for backward compatibility.
     */
    public static final Set<String> SUPPORTED_TYPES = Set.of(
             "webhook", "end", "agent", "engine-task", "decision-table", "script",
             "approval-gate", "condition", "inclusive", "parallel", "event-gateway",
             "message-catch", "timer", "signal", "human-input", "call-process", "for-each");

    private static final String APL_VALIDATION_CODE = "ABADA-APL-VALIDATION-001";

    private final YAMLMapper yamlMapper = new YAMLMapper();

    private final Set<String> allowedAgentModels;
    private final boolean enforceDeploymentPolicy;
    private volatile java.util.function.Supplier<Set<String>> discoveredAgentModels = Set::of;

    /**
     * Agent models this parser accepts: the operator's allow-list plus the models
     * the configured providers list (see {@code AiModelDiscoveryService}); empty
     * when the operator disabled the check.
     */
    public Set<String> allowedAgentModels() {
        if (allowedAgentModels.isEmpty()) return allowedAgentModels;
        Set<String> discovered = discoveredAgentModels.get();
        if (discovered == null || discovered.isEmpty()) return allowedAgentModels;
        Set<String> all = new java.util.TreeSet<>(allowedAgentModels);
        all.addAll(discovered);
        return java.util.Collections.unmodifiableSet(all);
    }

    /** The Spring-managed parser also accepts the models the configured providers list. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDiscoveredAgentModels(
            org.springframework.beans.factory.ObjectProvider<com.abada.engine.llm.AiModelDiscoveryService> discovered) {
        withDiscoveredAgentModels(() -> {
            com.abada.engine.llm.AiModelDiscoveryService service = discovered.getIfAvailable();
            return service == null ? Set.of() : service.get();
        });
    }

    /** Adds the models discovered from the configured providers to the allow-list. */
    public AplParser withDiscoveredAgentModels(java.util.function.Supplier<Set<String>> discovered) {
        this.discoveredAgentModels = discovered == null ? Set::of : discovered;
        return this;
    }

    public AplParser() {
        this(DEFAULT_ALLOWED_AGENT_MODELS);
    }

    /**
     * @param allowedAgentModelsCsv comma-separated model ids an agent node may
     *        declare; a blank value disables the check.
     */
    @org.springframework.beans.factory.annotation.Autowired
    public AplParser(@org.springframework.beans.factory.annotation.Value(
            "${abada.agent.allowed-models:" + DEFAULT_ALLOWED_AGENT_MODELS + "}") String allowedAgentModelsCsv) {
        this(allowedAgentModelsCsv, true);
    }

    /**
     * @param enforceDeploymentPolicy when true (deployment and authoring), every
     *        expression must compile as CEL and scripts/delegates must satisfy the
     *        operator {@link com.abada.engine.expression.ExecutionPolicy}. Reloading
     *        already-deployed definitions passes false.
     */
    public AplParser(String allowedAgentModelsCsv, boolean enforceDeploymentPolicy) {
        this.enforceDeploymentPolicy = enforceDeploymentPolicy;
        this.allowedAgentModels = allowedAgentModelsCsv == null || allowedAgentModelsCsv.isBlank()
                ? Set.of()
                : Arrays.stream(allowedAgentModelsCsv.split(","))
                        .map(String::strip).filter(value -> !value.isBlank())
                        .collect(Collectors.toUnmodifiableSet());
    }

    private static BpmnValidationException validation(String message) {
        return validation(null, message);
    }

    /**
     * @param field JSON Pointer of the offending value: absolute ({@code /flow/entry})
     *        or relative to the current node ({@code temperature}); null for the node itself.
     */
    private static BpmnValidationException validation(String field, String message) {
        return BpmnValidationException.single(new BpmnValidationIssue(
                APL_VALIDATION_CODE, ValidationSeverity.ERROR, message,
                null, null, LANGUAGE_VERSION, null, null, field));
    }

    /** Attaches the node id and anchors relative paths under the node's pointer. */
    private static List<BpmnValidationIssue> locate(BpmnValidationException exception, String nodeId,
            String nodePointer) {
        List<BpmnValidationIssue> located = new ArrayList<>();
        for (BpmnValidationIssue issue : exception.getIssues()) {
            String path = issue.path();
            if (path == null) path = nodePointer;
            else if (!path.startsWith("/")) path = nodePointer + "/" + path;
            located.add(new BpmnValidationIssue(issue.code(), issue.severity(), issue.message(),
                    issue.processDefinitionId(), issue.elementId() == null ? nodeId : issue.elementId(),
                    issue.namespace(), issue.sourceLocation(), issue.suggestedResolution(), path));
        }
        return located;
    }

    /**
     * Content sniffing shared by all load paths: a definition is native APL
     * when its first meaningful line declares the {@code abada.io/v1} language
     * version (everything the Studio emits); anything starting with {@code <}
     * is treated as BPMN XML.
     */
    public static boolean isAplSource(byte[] source) {
        if (source == null || source.length == 0) return false;
        String text = new String(source, StandardCharsets.UTF_8).trim();
        if (text.isEmpty() || text.startsWith("<")) return false;
        String first = text.lines().map(String::trim)
                .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                .findFirst().orElse("");
        return "version: abada.io/v1".equals(first);
    }

    public ParsedProcessDefinition parse(byte[] source) {
        return parseDetailed(source).definition();
    }

    public BpmnParseResult parseDetailed(byte[] source) {
        List<BpmnValidationIssue> warnings = new ArrayList<>();
        try {
            return compile(source, warnings);
        } catch (BpmnValidationException exception) {
            // Errors first, then every warning gathered before the failure.
            List<BpmnValidationIssue> issues = new ArrayList<>(exception.getIssues());
            issues.addAll(warnings);
            throw new BpmnValidationException(issues);
        }
    }

    private BpmnParseResult compile(byte[] source, List<BpmnValidationIssue> warnings) {
        if (source == null || source.length == 0) {
            throw validation("/", "APL source is empty");
        }
        if (source.length > MAX_DEPLOYMENT_BYTES) {
            throw validation("/", "APL deployment exceeds the 10 MiB input limit");
        }
        String rawSource = new String(source, StandardCharsets.UTF_8);
        JsonNode root;
        try {
            root = yamlMapper.readTree(rawSource);
        } catch (IOException exception) {
            throw validation("/", "APL source is not valid YAML: " + exception.getMessage());
        }
        if (root == null || !root.isObject()) {
            throw validation("/", "APL source must be a YAML mapping");
        }
        if (!LANGUAGE_VERSION.equals(root.path("version").asText())) {
            throw validation("/version", "Unsupported APL language version '" + root.path("version").asText()
                    + "' — only '" + LANGUAGE_VERSION + "' is supported");
        }
        warnings.addAll(AplSchema.instance().validate(root));

        String name = root.path("metadata").path("name").asText(null);
        if (name == null || name.isBlank()) {
            throw validation("/metadata/name", "metadata.name is required");
        }
        String declaredKey = root.path("metadata").path("key").asText(null);
        String processId = declaredKey == null || declaredKey.isBlank()
                ? name.replaceAll("[^a-zA-Z0-9]", "_").toLowerCase(Locale.ROOT)
                : declaredKey;
        if (processId.isBlank()) {
            throw validation("/metadata/name", "metadata.name must contain at least one alphanumeric character");
        }
        if (declaredKey != null && !declaredKey.isBlank()
                && !processId.matches("[a-z][a-z0-9_-]{0,127}")) {
            throw validation("/metadata/key", "metadata.key must match [a-z][a-z0-9_-]{0,127}");
        }

        JsonNode flow = root.path("flow");
        if (!flow.isObject()) {
            throw validation("/flow", "flow (with entry and nodes) is required");
        }
        String entry = flow.path("entry").asText(null);
        if (entry == null || entry.isBlank()) {
            throw validation("/flow/entry", "flow.entry is required");
        }
        JsonNode rawNodes = flow.path("nodes");
        if (!rawNodes.isArray() || rawNodes.isEmpty()) {
            throw validation("/flow/nodes", "flow.nodes must declare at least one node");
        }

        List<BpmnValidationIssue> errors = new ArrayList<>();
        errors.addAll(AplVariables.declarationErrors(root));
        com.abada.engine.core.model.EntityBindingMeta entityBinding =
                parseEntityBinding(root.path("metadata").path("entity"), errors);
        Map<String, JsonNode> nodesById = new LinkedHashMap<>();
        Map<String, String> pointerById = new LinkedHashMap<>();
        for (int index = 0; index < rawNodes.size(); index++) {
            JsonNode node = rawNodes.get(index);
            String pointer = "/flow/nodes/" + index;
            String nodeId = node.path("id").asText();
            if (nodeId == null || nodeId.isBlank()) {
                errors.add(issueAt(pointer + "/id", null, "every flow node must declare a non-empty id"));
            } else if (nodesById.containsKey(nodeId)) {
                errors.add(issueAt(pointer + "/id", nodeId, "duplicate node id '" + nodeId + "'"));
            } else if (nodeId.endsWith(OUTCOME_GATEWAY_SUFFIX)) {
                errors.add(issueAt(pointer + "/id", nodeId,
                        "node id '" + nodeId + "' uses the reserved suffix '" + OUTCOME_GATEWAY_SUFFIX + "'"));
            } else {
                nodesById.put(nodeId, node);
                pointerById.put(nodeId, pointer);
            }
        }
        if (!nodesById.containsKey(entry)) {
            errors.add(issueAt("/flow/entry", null, "flow.entry '" + entry + "' does not match any node id"));
        } else if (!"webhook".equals(nodesById.get(entry).path("type").asText())) {
            errors.add(issueAt("/flow/entry", entry, "flow.entry '" + entry + "' must reference a webhook node"));
        }
        for (Map.Entry<String, JsonNode> candidate : nodesById.entrySet()) {
            if (!candidate.getKey().equals(entry) && "webhook".equals(candidate.getValue().path("type").asText())) {
                errors.add(issueAt(pointerById.get(candidate.getKey()) + "/type", candidate.getKey(),
                        "exactly one webhook node is allowed; '" + candidate.getKey() + "' is a second start"));
            }
        }

        Map<String, String> nextByNode = new LinkedHashMap<>();
        List<SequenceFlow> flows = new ArrayList<>();
        Set<String> flowIds = new HashSet<>();
        Map<String, TaskMeta> userTasks = new LinkedHashMap<>();
        Map<String, ServiceTaskMeta> serviceTasks = new LinkedHashMap<>();
        Map<String, ScriptTaskMeta> scriptTasks = new LinkedHashMap<>();
        Map<String, DecisionTableMeta> decisionTables = new LinkedHashMap<>();
        Map<String, EventMeta> events = new LinkedHashMap<>();
        Map<String, GatewayMeta> gateways = new LinkedHashMap<>();
        Map<String, Object> endEvents = new LinkedHashMap<>();
        Map<String, LoopMeta> loops = new LinkedHashMap<>();
        Map<String, CallProcessMeta> callProcesses = new LinkedHashMap<>();
        Map<String, ForEachMeta> forEachNodes = new LinkedHashMap<>();
        Map<String, ParsedProcessDefinition.EvidenceOverride> evidenceOverrides = new LinkedHashMap<>();
        Map<String, List<DelegationMeta>> delegations = new LinkedHashMap<>();

        // Each node is compiled independently so one invalid node never hides another's errors.
        for (Map.Entry<String, JsonNode> compiled : nodesById.entrySet()) {
            String nodeId = compiled.getKey();
            JsonNode node = compiled.getValue();
            String type = node.path("type").asText();
            String nodeName = node.hasNonNull("description") ? node.path("description").asText() : null;
            try {
                switch (type) {
                    case "webhook" -> { /* start; routed via `next` */ }
                    case "end" -> {
                        if (node.hasNonNull("next")) {
                            throw validation("next", "end node '" + nodeId + "' must not declare a 'next' node");
                        }
                        endEvents.put(nodeId, nodeId);
                    }
                    case "agent" -> {
                        serviceTasks.put(nodeId, new ServiceTaskMeta(nodeId, nodeName, null, AGENT_EXTERNAL_TOPIC,
                                parseAgentWork(node, nodeId, pointerById.get(nodeId), warnings)));
                        ParsedProcessDefinition.EvidenceOverride evidence = parseEvidence(node, nodeId);
                        if (evidence != null) evidenceOverrides.put(nodeId, evidence);
                        List<DelegationMeta> delegates = parseDelegates(node, nodeId, processId);
                        if (!delegates.isEmpty()) delegations.put(nodeId, delegates);
                    }
                    case "engine-task" -> {
                        String topic = node.path("service").asText(null);
                        if (topic == null || topic.isBlank()) {
                            throw validation("service", "engine-task node '" + nodeId + "' requires the 'service' topic");
                        }
                        serviceTasks.put(nodeId, new ServiceTaskMeta(nodeId, nodeName, null, topic));
                    }
                    case "decision-table" -> {
                        String decisionKey = node.path("decisionKey").asText("DMN_" + nodeId.toUpperCase(Locale.ROOT));
                        String hitPolicy = node.path("hitPolicy").asText("FIRST").toUpperCase(Locale.ROOT);
                        if (!Set.of("FIRST", "UNIQUE", "COLLECT").contains(hitPolicy)) {
                            throw validation("hitPolicy", "decision-table node '" + nodeId + "' declares unsupported hitPolicy '"
                                    + node.path("hitPolicy").asText() + "'; expected FIRST, UNIQUE or COLLECT");
                        }
                        decisionTables.put(nodeId, new DecisionTableMeta(nodeId, nodeName, decisionKey,
                                hitPolicy, parseInputs(node, nodeId), parseRules(node, nodeId)));
                    }
                    case "script" -> {
                        String script = node.path("script").asText(null);
                        if (script == null || script.isBlank()) {
                            throw validation("script", "script node '" + nodeId + "' requires a non-empty 'script' body");
                        }
                        String format = node.path("format").asText("javascript");
                        if (format.isBlank()) {
                            throw validation("format", "script node '" + nodeId + "' must not declare an empty 'format'");
                        }
                        scriptTasks.put(nodeId, new ScriptTaskMeta(nodeId, nodeName, format, script));
                    }
                    case "approval-gate" -> {
                        JsonNode assignees = node.path("assignees");
                        if (!assignees.isArray() || assignees.isEmpty()) {
                            throw validation("assignees", "approval-gate node '" + nodeId + "' requires a non-empty 'assignees' list");
                        }
                        List<String> groups = new ArrayList<>();
                        for (JsonNode assignee : assignees) {
                            String group = assignee.asText(null);
                            if (group == null || group.isBlank()) {
                                throw validation("assignees", "approval-gate node '" + nodeId + "' has an empty assignee");
                            }
                            groups.add(group);
                        }
                        TaskMeta gateTask = withSla(
                                new TaskMeta(nodeId, nodeName, null, List.of(), groups, null, null, null, null, null),
                                node, nodeId);
                        gateTask.setOutcomes(parseOutcomes(node, nodeId, nodesById));
                        userTasks.put(nodeId, gateTask);
                    }
                    case "condition" -> {
                        if (node.hasNonNull("next")) {
                            throw validation("next", "condition node '" + nodeId + "' routes via 'rules', not 'next'");
                        }
                        JsonNode rules = node.path("rules");
                        if (!rules.isArray() || rules.isEmpty()) {
                            throw validation("rules", "condition node '" + nodeId + "' requires a non-empty rules list");
                        }
                        List<SequenceFlow> conditionFlows = new ArrayList<>();
                        String defaultFlowId = null;
                        for (JsonNode rule : rules) {
                            boolean isElseRule = rule.path("else").asBoolean(false)
                                    || rule.path("else").isTextual();
                            String target = rule.path("then").asText(rule.path("else").asText(null));
                            if (target == null || target.isBlank() || "true".equals(target)) {
                                throw validation("rules", "condition node '" + nodeId + "' rule must declare a 'then' target");
                            }
                            if (!nodesById.containsKey(target)) {
                                throw validation("rules", "condition node '" + nodeId + "' routes to undeclared node '" + target + "'");
                            }
                            String condition = rule.path("if").asText(null);
                            if (!isElseRule && (condition == null || condition.isBlank())) {
                                throw validation("rules", "condition node '" + nodeId
                                        + "' rule must declare an 'if' condition unless it is the else rule");
                            }
                            String flowId = flowIdFor(nodeId, target, flowIds);
                            if (isElseRule) {
                                if (defaultFlowId != null) {
                                    throw validation("rules", "condition node '" + nodeId
                                            + "' declares more than one else/default rule");
                                }
                                defaultFlowId = flowId;
                            }
                            SequenceFlow conditionFlow = new SequenceFlow(flowId, nodeId, target, null, condition,
                                    isElseRule);
                            conditionFlows.add(conditionFlow);
                            flows.add(conditionFlow);
                        }
                        if (defaultFlowId == null && !conditionFlows.isEmpty()) {
                            SequenceFlow lastFlow = conditionFlows.get(conditionFlows.size() - 1);
                            defaultFlowId = lastFlow.getId();
                            flows.remove(lastFlow);
                            flows.add(new SequenceFlow(lastFlow.getId(), lastFlow.getSourceRef(),
                                    lastFlow.getTargetRef(), null, lastFlow.getConditionExpression(), true));
                        }
                        gateways.put(nodeId, new GatewayMeta(nodeId, GatewayMeta.Type.EXCLUSIVE, defaultFlowId));
                    }
                    case "inclusive" -> {
                        JsonNode rules = node.path("rules");
                        if (!rules.isMissingNode()) {
                            if (node.hasNonNull("next")) {
                                throw validation("next", "inclusive fork node '" + nodeId
                                        + "' must not combine 'rules' and 'next'");
                            }
                            if (!rules.isArray() || rules.isEmpty()) {
                                throw validation("rules", "inclusive fork node '" + nodeId
                                        + "' requires a non-empty rules list");
                            }
                            String defaultFlowId = null;
                            for (JsonNode rule : rules) {
                                boolean isElseRule = rule.path("else").asBoolean(false)
                                        || rule.path("else").isTextual();
                                String target = rule.path("then").asText(rule.path("else").asText(null));
                                if (target == null || target.isBlank() || "true".equals(target)) {
                                    throw validation("rules", "inclusive fork node '" + nodeId
                                            + "' rule must declare a 'then' target");
                                }
                                if (!nodesById.containsKey(target)) {
                                    throw validation("rules", "inclusive fork node '" + nodeId
                                            + "' routes to undeclared node '" + target + "'");
                                }
                                String condition = rule.path("if").asText(null);
                                if (!isElseRule && (condition == null || condition.isBlank())) {
                                    throw validation("rules", "inclusive fork node '" + nodeId
                                            + "' rule must declare an 'if' condition unless it is the else rule");
                                }
                                String flowId = flowIdFor(nodeId, target, flowIds);
                                if (isElseRule) {
                                    if (defaultFlowId != null) {
                                        throw validation("rules", "inclusive fork node '" + nodeId
                                                + "' declares more than one else/default rule");
                                    }
                                    defaultFlowId = flowId;
                                }
                                flows.add(new SequenceFlow(flowId, nodeId, target, null, condition, isElseRule));
                            }
                            gateways.put(nodeId,
                                    new GatewayMeta(nodeId, GatewayMeta.Type.INCLUSIVE, defaultFlowId));
                        } else {
                            if (!node.hasNonNull("next")) {
                                throw validation("next", "inclusive node '" + nodeId
                                        + "' must declare either 'rules' (fork) or 'next' (join)");
                            }
                            gateways.put(nodeId, new GatewayMeta(nodeId, GatewayMeta.Type.INCLUSIVE, null));
                        }
                    }
                    case "parallel" -> {
                        JsonNode branches = node.path("branches");
                        if (!branches.isMissingNode() && !branches.isNull()) {
                            if (node.hasNonNull("next")) {
                                throw validation("next", "parallel node '" + nodeId
                                        + "' must not combine 'branches' and 'next'");
                            }
                            if (!branches.isArray() || branches.size() < 2) {
                                throw validation("branches", "parallel node '" + nodeId
                                        + "' 'branches' must declare at least two distinct target nodes");
                            }
                            Set<String> branchTargets = new HashSet<>();
                            for (JsonNode branch : branches) {
                                String target = branch.asText(null);
                                if (target == null || target.isBlank()) {
                                    throw validation("branches", "parallel node '" + nodeId + "' has an empty branch target");
                                }
                                if (!nodesById.containsKey(target)) {
                                    throw validation("branches", "parallel node '" + nodeId
                                            + "' 'branches' target '" + target + "' is not a declared node");
                                }
                                if (!branchTargets.add(target)) {
                                    throw validation("branches", "parallel node '" + nodeId
                                            + "' lists duplicate branch target '" + target + "'");
                                }
                                flows.add(new SequenceFlow(flowIdFor(nodeId, target, flowIds),
                                        nodeId, target, null, null, false));
                            }
                        }
                        gateways.put(nodeId, new GatewayMeta(nodeId, GatewayMeta.Type.PARALLEL, null));
                    }
                    case "event-gateway" -> {
                        if (node.hasNonNull("next")) {
                            throw validation("events", "event-gateway node '" + nodeId
                                    + "' routes via its 'events', not 'next'");
                        }
                        JsonNode eventNodes = node.path("events");
                        if (!eventNodes.isArray() || eventNodes.size() < 2) {
                            throw validation("events", "event-gateway node '" + nodeId
                                    + "' requires at least two 'events' catch children");
                        }
                        Set<String> competingNames = new HashSet<>();
                        for (int index = 0; index < eventNodes.size(); index++) {
                            JsonNode child = eventNodes.get(index);
                            String childType = child.path("type").asText(null);
                            String childId = nodeId + "_e" + index;
                            String childNext = child.path("next").asText(null);
                            if (childNext == null || childNext.isBlank()) {
                                throw validation("events", "event '" + (childType == null ? "?" : childType)
                                        + "' in event-gateway '" + nodeId + "' requires a 'next' target");
                            }
                            if (!nodesById.containsKey(childNext)) {
                                throw validation("events", "event in event-gateway '" + nodeId
                                        + "' routes to undeclared node '" + childNext + "'");
                            }
                            EventMeta childEvent = switch (childType) {
                                case "message-catch" -> {
                                    String message = child.path("message").asText(null);
                                    if (message == null || message.isBlank()) {
                                        throw validation("events", "event-gateway '" + nodeId
                                                + "' message-catch event requires a non-empty 'message' name");
                                    }
                                    if (!competingNames.add("MESSAGE:" + message)) {
                                        throw validation("events", "event-gateway '" + nodeId
                                                + "' declares duplicate competing message '" + message + "'");
                                    }
                                    yield new EventMeta(childId, child.path("description").asText(null),
                                            EventMeta.EventType.MESSAGE, message);
                                }
                                case "timer" -> {
                                    String duration = child.path("duration").asText(null);
                                    if (duration == null || duration.isBlank()) {
                                        throw validation("events", "event-gateway '" + nodeId
                                                + "' timer event requires a non-empty 'duration'");
                                    }
                                    try {
                                        Duration.parse(duration);
                                    } catch (Exception exception) {
                                        throw validation("events", "event-gateway '" + nodeId
                                                + "' timer event declares invalid ISO-8601 duration '" + duration + "'");
                                    }
                                    yield new EventMeta(childId, child.path("description").asText(null),
                                            EventMeta.EventType.TIMER, duration);
                                }
                                case "signal" -> {
                                    String signal = child.path("signal").asText(null);
                                    if (signal == null || signal.isBlank()) {
                                        throw validation("events", "event-gateway '" + nodeId
                                                + "' signal event requires a non-empty 'signal' name");
                                    }
                                    if (!competingNames.add("SIGNAL:" + signal)) {
                                        throw validation("events", "event-gateway '" + nodeId
                                                + "' declares duplicate competing signal '" + signal + "'");
                                    }
                                    yield new EventMeta(childId, child.path("description").asText(null),
                                            EventMeta.EventType.SIGNAL, signal);
                                }
                                default -> throw validation("events", "event-gateway '" + nodeId
                                        + "' declares unsupported event type '" + childType
                                        + "'; expected message-catch, timer or signal");
                            };
                            events.put(childId, childEvent);
                            flows.add(new SequenceFlow(flowIdFor(nodeId, childId, flowIds),
                                    nodeId, childId, null, null, false));
                            flows.add(new SequenceFlow(flowIdFor(childId, childNext, flowIds),
                                    childId, childNext, null, null, false));
                        }
                        gateways.put(nodeId, new GatewayMeta(nodeId, GatewayMeta.Type.EVENT, null));
                    }
                    case "message-catch" -> {
                        String message = node.path("message").asText(null);
                        if (message == null || message.isBlank()) {
                            throw validation("message", "message-catch node '" + nodeId + "' requires a non-empty 'message' name");
                        }
                        events.put(nodeId, new EventMeta(nodeId, nodeName, EventMeta.EventType.MESSAGE, message));
                    }
                    case "timer" -> {
                        String duration = node.path("duration").asText(null);
                        if (duration == null || duration.isBlank()) {
                            throw validation("duration", "timer node '" + nodeId + "' requires a non-empty 'duration'");
                        }
                        try {
                            Duration.parse(duration);
                        } catch (Exception exception) {
                            throw validation("duration", "timer node '" + nodeId
                                    + "' declares invalid ISO-8601 duration '" + duration + "'");
                        }
                        events.put(nodeId, new EventMeta(nodeId, nodeName, EventMeta.EventType.TIMER, duration));
                    }
                    case "signal" -> {
                        String signal = node.path("signal").asText(null);
                        if (signal == null || signal.isBlank()) {
                            throw validation("signal", "signal node '" + nodeId + "' requires a non-empty 'signal' name");
                        }
                        events.put(nodeId, new EventMeta(nodeId, nodeName, EventMeta.EventType.SIGNAL, signal));
                    }
                    case "call-process" -> {
                        if (!node.hasNonNull("next")) {
                            throw validation("next", "call-process node '" + nodeId + "' requires 'next'");
                        }
                        callProcesses.put(nodeId, parseCallProcess(node, nodeId, nodeName, processId));
                    }
                    case "for-each" -> {
                        if (!node.hasNonNull("next")) {
                            throw validation("next", "for-each node '" + nodeId + "' requires 'next'");
                        }
                        ForEachMeta forEach = parseForEach(node, nodeId);
                        forEachNodes.put(nodeId, forEach);
                        // Pinned, depth-checked and cancelled like a call; the item input is set by the engine.
                        CallProcessMeta call = parseCallProcess(node, nodeId, nodeName, processId);
                        Map<String, String> inputs = new LinkedHashMap<>(call.inputs());
                        if (inputs.containsKey(forEach.itemInput())) {
                            throw validation("inputs/" + forEach.itemInput(), "for-each node '" + nodeId + "' sets '"
                                    + forEach.itemInput() + "' itself from each item; remove it from inputs");
                        }
                        inputs.put(forEach.itemInput(), ForEachMeta.ITEM_PLACEHOLDER);
                        callProcesses.put(nodeId, new CallProcessMeta(nodeId, nodeName, call.processKey(), inputs,
                                call.outputs(), call.maxDepth()));
                    }
                    case "human-input" -> {
                        // Canonical APL field is `formKey`; `formId` remains a
                        // deprecated alias so existing documents keep deploying.
                        String formKey = textField(node, "formKey", "formId");
                        JsonNode assignees = node.path("assignees");
                        if (!assignees.isArray() || assignees.isEmpty()) {
                            throw validation("assignees", "human-input node '" + nodeId + "' requires a non-empty 'assignees' list");
                        }
                        List<String> groups = new ArrayList<>();
                        for (JsonNode assignee : assignees) {
                            String group = assignee.asText(null);
                            if (group == null || group.isBlank()) {
                                throw validation("assignees", "human-input node '" + nodeId + "' has an empty assignee");
                            }
                            groups.add(group);
                        }
                        TaskMeta humanTask = withSla(
                                new TaskMeta(nodeId, nodeName, null, List.of(), groups, formKey, null, null, null, null),
                                node, nodeId);
                        humanTask.setOutcomes(parseOutcomes(node, nodeId, nodesById));
                        userTasks.put(nodeId, humanTask);
                    }
                    default -> throw validation("type", "unsupported node type '" + type + "' for node '" + nodeId
                            + "'; supported: " + String.join(", ", SUPPORTED_TYPES));
                }
                if (node.has("loop")) {
                    loops.put(nodeId, parseLoop(node, nodeId, type, nodesById));
                }
            } catch (BpmnValidationException exception) {
                errors.addAll(locate(exception, nodeId, pointerById.get(nodeId)));
            }
            try {
                if (node.hasNonNull("next")) {
                    String next = node.path("next").asText();
                    if (next == null || next.isBlank()) {
                        throw validation("next", "node '" + nodeId + "' declares an empty 'next' target");
                    }
                    if (!nodesById.containsKey(next)) {
                        throw validation("next", "flow target '" + next + "' of node '" + nodeId + "' is not a declared node");
                    }
                    nextByNode.put(nodeId, next);
                    flows.add(new SequenceFlow(flowIdFor(nodeId, next, flowIds), nodeId, next, null, null, false));
                }
            } catch (BpmnValidationException exception) {
                errors.addAll(locate(exception, nodeId, pointerById.get(nodeId)));
            }
        }

        List<BoundaryMeta> boundaries = new ArrayList<>();
        Map<String, List<AgentRouteMeta>> agentRoutes = new LinkedHashMap<>();
        if (errors.isEmpty()) {
            addBoundaries(nodesById, pointerById, flows, flowIds, boundaries, agentRoutes, errors);
        }
        Map<String, ReviewedByMeta> reviews = new LinkedHashMap<>();
        if (errors.isEmpty()) {
            parseReviews(nodesById, pointerById, flows, userTasks, reviews, errors);
        }
        if (!errors.isEmpty()) throw new BpmnValidationException(errors);

        String definitionId = processId;
        ParsedProcessDefinition definition = new ParsedProcessDefinition(definitionId, name, null, entry,
                userTasks, serviceTasks, scriptTasks, decisionTables,
                flows, gateways, events, endEvents,
                rawSource, null, null).withLoops(loops).withBoundaries(boundaries).withCallProcesses(callProcesses).withForEach(forEachNodes)
                .withEvidenceOverrides(evidenceOverrides).withAgentRoutes(agentRoutes)
                .withDelegations(delegations).withReviews(reviews)
                .withSensitiveVariables(AplVariables.sensitiveNames(root))
                .withEntityBinding(entityBinding);
        if (enforceDeploymentPolicy) {
            // Every cycle must be bounded. Checked on deployment only, like the
            // execution policy, so reloading stored definitions never changes.
            List<BpmnValidationIssue> loopIssues = relocate(
                    LoopRules.check(definition, APL_VALIDATION_CODE, LANGUAGE_VERSION), pointerById);
            List<BpmnValidationIssue> loopErrors = loopIssues.stream()
                    .filter(issue -> issue.severity() == ValidationSeverity.ERROR).toList();
            if (!loopErrors.isEmpty()) throw new BpmnValidationException(loopErrors);
            loopIssues.stream().filter(issue -> issue.severity() != ValidationSeverity.ERROR).forEach(warnings::add);
            // Decision-table rules, each issue pinned to its rule (`/flow/nodes/<i>/rules/<j>`).
            List<BpmnValidationIssue> tableErrors = new ArrayList<>();
            for (DecisionTableMeta table : decisionTables.values()) {
                String pointer = pointerById.get(table.id());
                for (BpmnValidationIssue issue : DecisionTableRules.check(table, APL_VALIDATION_CODE,
                        LANGUAGE_VERSION, definition.getId())) {
                    tableErrors.add(pointer == null ? issue : new BpmnValidationIssue(issue.code(), issue.severity(),
                            issue.message(), issue.processDefinitionId(), issue.elementId(), issue.namespace(),
                            issue.sourceLocation(), issue.suggestedResolution(), pointer + "/" + issue.path()));
                }
            }
            if (!tableErrors.isEmpty()) throw new BpmnValidationException(tableErrors);
            try {
                com.abada.engine.expression.DefinitionPolicyValidator.validate(definition, APL_VALIDATION_CODE,
                        LANGUAGE_VERSION);
            } catch (BpmnValidationException exception) {
                throw new BpmnValidationException(relocate(exception.getIssues(), pointerById));
            }
        }
        warnings.addAll(AplVariables.analyze(root, definition, pointerById));
        return new BpmnParseResult(
                definition,
                new CompatibilityReport(Set.of(CompatibilityProfiles.ABADA_NATIVE),
                        List.of(new CompatibilityMapping("abada.io/v1 APL source",
                                "Abada canonical process model", definitionId,
                                "Native APL definitions compile directly into the executable graph "
                                        + "without an XML round-trip.")),
                        List.copyOf(warnings)),
                List.of(CompatibilityProfiles.ABADA_NATIVE),
                Set.of(LANGUAGE_VERSION));
    }

    private static BpmnValidationIssue issueAt(String path, String elementId, String message) {
        return new BpmnValidationIssue(APL_VALIDATION_CODE, ValidationSeverity.ERROR, message,
                null, elementId, LANGUAGE_VERSION, null, null, path);
    }

    /** Anchors issues raised against the compiled graph (by element id) to their APL node. */
    private static List<BpmnValidationIssue> relocate(List<BpmnValidationIssue> issues,
            Map<String, String> pointerById) {
        List<BpmnValidationIssue> located = new ArrayList<>();
        for (BpmnValidationIssue issue : issues) {
            String elementId = issue.elementId();
            String owner = elementId == null ? null : elementId.endsWith(OUTCOME_GATEWAY_SUFFIX)
                    ? elementId.substring(0, elementId.length() - OUTCOME_GATEWAY_SUFFIX.length())
                    : elementId.replaceAll("_e\\d+$", "");
            String pointer = pointerById.containsKey(elementId) ? pointerById.get(elementId)
                    : owner == null ? null : pointerById.get(owner);
            located.add(issue.path() != null || pointer == null ? issue : issue.withLocation(elementId, pointer));
        }
        return located;
    }

    /** {@code evidence: { payloads, retention_days }} of an agent node; null when absent. */
    private static ParsedProcessDefinition.EvidenceOverride parseEvidence(JsonNode node, String nodeId) {
        JsonNode evidence = node.path("evidence");
        if (evidence.isMissingNode() || evidence.isNull()) return null;
        if (!evidence.isObject()) {
            throw validation("evidence", "agent node '" + nodeId + "' evidence must be { payloads, retention_days }");
        }
        String payloads = null;
        if (evidence.has("payloads")) {
            payloads = evidence.path("payloads").asText("").strip();
            if (!List.of("none", "redacted", "full").contains(payloads)) {
                throw validation("evidence/payloads", "agent node '" + nodeId
                        + "' evidence.payloads must be none, redacted or full");
            }
        }
        Integer days = null;
        if (evidence.has("retention_days")) {
            JsonNode raw = evidence.path("retention_days");
            if (!raw.isIntegralNumber() || raw.asInt() < 1 || raw.asInt() > 3650) {
                throw validation("evidence/retention_days", "agent node '" + nodeId
                        + "' evidence.retention_days must be an integer between 1 and 3650");
            }
            days = raw.asInt();
        }
        return new ParsedProcessDefinition.EvidenceOverride(payloads, days);
    }

    /** {@code metadata.entity} problems that do not depend on the project (ADR-004, B2). */
    public static final String ENTITY_CODE = "ABADA-APL-ENTITY-001";
    private static final java.util.regex.Pattern ENTITY_FIELD = java.util.regex.Pattern.compile("[a-z][a-z0-9_]{0,63}");

    /**
     * {@code metadata.entity}: {@code type} (an Entity Type key of the project),
     * {@code mode} ({@code create}; {@code read} and {@code change} arrive with
     * B3 and B4), {@code seal_on} ({@code end}) and {@code mapping} (entity
     * field to expression). Checks against the type itself happen at deployment.
     */
    private static com.abada.engine.core.model.EntityBindingMeta parseEntityBinding(JsonNode node,
            List<BpmnValidationIssue> errors) {
        if (node.isMissingNode() || node.isNull()) return null;
        String at = "/metadata/entity";
        if (!node.isObject()) {
            errors.add(entityIssue(at, "metadata.entity must be a mapping with type, mode and mapping"));
            return null;
        }
        int before = errors.size();
        String type = node.path("type").asText("");
        if (!PROCESS_KEY.matcher(type).matches()) {
            errors.add(entityIssue(at + "/type", "metadata.entity.type must name an Entity Type key of this project"));
        }
        String modeName = node.path("mode").asText("create");
        com.abada.engine.core.model.EntityBindingMeta.Mode mode = null;
        switch (modeName) {
            case "create" -> mode = com.abada.engine.core.model.EntityBindingMeta.Mode.CREATE;
            case "read", "change" -> errors.add(entityIssue(at + "/mode", "metadata.entity.mode '" + modeName
                    + "' is not available yet: this version seals new entities only (mode: create)"));
            default -> errors.add(entityIssue(at + "/mode", "metadata.entity.mode must be create, read or change"));
        }
        String sealOn = node.path("seal_on").asText("end");
        if (!"end".equals(sealOn)) {
            errors.add(entityIssue(at + "/seal_on", "metadata.entity.seal_on must be 'end': the entity is sealed"
                    + " when the instance completes"));
        }
        Map<String, String> mapping = new LinkedHashMap<>();
        JsonNode rawMapping = node.path("mapping");
        if (!rawMapping.isObject() || rawMapping.isEmpty()) {
            errors.add(entityIssue(at + "/mapping", "metadata.entity.mapping must map at least one entity field"
                    + " to an expression"));
        } else {
            for (var entry : rawMapping.properties()) {
                String field = entry.getKey();
                String pointer = at + "/mapping/" + field;
                if (!ENTITY_FIELD.matcher(field).matches()) {
                    errors.add(entityIssue(pointer, "'" + field + "' is not an entity field name"));
                    continue;
                }
                if (!entry.getValue().isTextual() || entry.getValue().asText().isBlank()) {
                    errors.add(entityIssue(pointer, "field '" + field + "' must map to an expression such as ${applicant.name}"));
                    continue;
                }
                String expression = entry.getValue().asText();
                try {
                    com.abada.engine.expression.WorkflowExpressions.compile(expression);
                } catch (com.abada.engine.expression.ExpressionCompileException exception) {
                    errors.add(entityIssue(pointer, "field '" + field + "' is not a valid expression: "
                            + exception.getMessage()));
                    continue;
                }
                mapping.put(field, expression);
            }
        }
        if (errors.size() > before) return null;
        return new com.abada.engine.core.model.EntityBindingMeta(type, mode,
                com.abada.engine.core.model.EntityBindingMeta.SealOn.END, mapping);
    }

    private static BpmnValidationIssue entityIssue(String path, String message) {
        return new BpmnValidationIssue(ENTITY_CODE, ValidationSeverity.ERROR, message, null, null, LANGUAGE_VERSION,
                null, null, path);
    }

    /** Deepest nesting a call-process node may ask for; the engine's limit may be lower. */
    public static final int MAX_CALL_DEPTH = 10;
    private static final java.util.regex.Pattern PROCESS_KEY = java.util.regex.Pattern.compile("[a-z][a-z0-9_-]{0,127}");
    private static final java.util.regex.Pattern VARIABLE = java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    /**
     * {@code call-process}: {@code process} (a key in the same project, pinned at
     * deployment), {@code inputs} (child variable to expression), {@code outputs}
     * (parent variable to child variable; at least one) and optional {@code max_depth}.
     */
    private static CallProcessMeta parseCallProcess(JsonNode node, String nodeId, String nodeName, String selfKey) {
        String process = node.path("process").asText("").strip();
        if (!PROCESS_KEY.matcher(process).matches()) {
            throw validation("process", "call-process node '" + nodeId
                    + "' requires 'process': the key of a process in this project");
        }
        if (process.equals(selfKey)) {
            throw validation("process", "call-process node '" + nodeId + "' calls its own process '" + process
                    + "'; recursion is not supported");
        }
        Map<String, String> inputs = new LinkedHashMap<>();
        JsonNode rawInputs = node.path("inputs");
        if (rawInputs.isObject()) {
            for (var entry : rawInputs.properties()) {
                if (!VARIABLE.matcher(entry.getKey()).matches()) {
                    throw validation("inputs/" + entry.getKey(), "call-process node '" + nodeId + "' input '"
                            + entry.getKey() + "' is not a variable name");
                }
                String expression = entry.getValue().isTextual() ? entry.getValue().asText()
                        : entry.getValue().toString();
                try {
                    com.abada.engine.expression.WorkflowExpressions.compile(expression);
                } catch (com.abada.engine.expression.ExpressionCompileException exception) {
                    throw validation("inputs/" + entry.getKey(), "call-process node '" + nodeId + "' input '"
                            + entry.getKey() + "' is not a valid expression: " + exception.getMessage());
                }
                inputs.put(entry.getKey(), expression);
            }
        } else if (!rawInputs.isMissingNode() && !rawInputs.isNull()) {
            throw validation("inputs", "call-process node '" + nodeId + "' inputs must map child variables to expressions");
        }
        Map<String, String> outputs = new LinkedHashMap<>();
        JsonNode rawOutputs = node.path("outputs");
        if (rawOutputs.isObject()) {
            for (var entry : rawOutputs.properties()) {
                String childVariable = entry.getValue().asText("");
                if (!VARIABLE.matcher(entry.getKey()).matches() || !VARIABLE.matcher(childVariable).matches()) {
                    throw validation("outputs/" + entry.getKey(), "call-process node '" + nodeId
                            + "' outputs map a parent variable to a child variable name");
                }
                outputs.put(entry.getKey(), childVariable);
            }
        }
        if (outputs.isEmpty()) {
            throw validation("outputs", "call-process node '" + nodeId + "' declares no outputs; name what the"
                    + " child returns (parent_variable: child_variable)");
        }
        Integer maxDepth = null;
        if (node.has("max_depth")) {
            JsonNode depth = node.path("max_depth");
            if (!depth.isIntegralNumber() || depth.asInt() < 1 || depth.asInt() > MAX_CALL_DEPTH) {
                throw validation("max_depth", "call-process node '" + nodeId + "' max_depth must be an integer"
                        + " between 1 and " + MAX_CALL_DEPTH);
            }
            maxDepth = depth.asInt();
        }
        return new CallProcessMeta(nodeId, nodeName, process, inputs, outputs, maxDepth);
    }

    /** Most items any for-each may declare; the engine's own limit ({@code abada.for-each.max-items}) may be lower. */
    public static final int MAX_FOR_EACH_ITEMS = 1000;
    public static final int MAX_FOR_EACH_PARALLEL = 50;

    /** {@code for-each}: the list expression, the item input, and the bounds that are required, never defaulted. */
    private static ForEachMeta parseForEach(JsonNode node, String nodeId) {
        String items = node.path("items").isTextual() ? node.path("items").asText().strip() : "";
        if (items.isEmpty()) {
            throw validation("items", "for-each node '" + nodeId + "' requires 'items': an expression for the list");
        }
        try {
            com.abada.engine.expression.WorkflowExpressions.compile(items);
        } catch (com.abada.engine.expression.ExpressionCompileException exception) {
            throw validation("items", "for-each node '" + nodeId + "' items is not a valid expression: "
                    + exception.getMessage());
        }
        String itemInput = node.path("item_input").asText("");
        if (!VARIABLE.matcher(itemInput).matches()) {
            throw validation("item_input", "for-each node '" + nodeId
                    + "' requires 'item_input': the child variable that receives each item");
        }
        JsonNode maxItems = node.path("max_items");
        if (!maxItems.isIntegralNumber() || maxItems.asInt() < 1 || maxItems.asInt() > MAX_FOR_EACH_ITEMS) {
            throw validation("max_items", "for-each node '" + nodeId + "' requires 'max_items', an integer between 1 and "
                    + MAX_FOR_EACH_ITEMS + ": the list is never unbounded");
        }
        int parallel = 1;
        if (node.has("max_parallel")) {
            JsonNode value = node.path("max_parallel");
            if (!value.isIntegralNumber() || value.asInt() < 1 || value.asInt() > MAX_FOR_EACH_PARALLEL) {
                throw validation("max_parallel", "for-each node '" + nodeId
                        + "' max_parallel must be an integer between 1 and " + MAX_FOR_EACH_PARALLEL);
            }
            parallel = value.asInt();
        }
        String results = node.path("results").asText("");
        if (!VARIABLE.matcher(results).matches()) {
            throw validation("results", "for-each node '" + nodeId
                    + "' requires 'results': the variable that receives the list of results");
        }
        return new ForEachMeta(nodeId, items, itemInput, maxItems.asInt(), parallel, results);
    }

    /**
     * {@code delegates: [{ process, outputs, approval, approvers, description, max_depth }]}
     * of an agent node: the processes its agent may start as a child through
     * the engine-provided tool {@code delegate:<process>}.
     */
    static List<DelegationMeta> parseDelegates(JsonNode node, String nodeId, String selfKey) {
        JsonNode raw = node.path("delegates");
        if (raw.isMissingNode() || raw.isNull()) return List.of();
        if (!raw.isArray()) {
            throw validation("delegates", "agent node '" + nodeId + "' delegates must be a list of"
                    + " { process, outputs }");
        }
        if (raw.size() > DelegationMeta.MAX_DELEGATES) {
            throw validation("delegates", "agent node '" + nodeId + "' may delegate to at most "
                    + DelegationMeta.MAX_DELEGATES + " processes");
        }
        List<DelegationMeta> parsed = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int index = 0; index < raw.size(); index++) {
            JsonNode entry = raw.get(index);
            String field = "delegates/" + index;
            if (!entry.isObject()) {
                throw validation(field, "agent node '" + nodeId + "' delegates entries are { process, outputs }");
            }
            String process = entry.path("process").asText("").strip();
            if (!PROCESS_KEY.matcher(process).matches()) {
                throw validation(field + "/process", "agent node '" + nodeId
                        + "' delegate needs 'process': the key of a process in this project");
            }
            if (process.equals(selfKey)) {
                throw validation(field + "/process", "agent node '" + nodeId + "' delegates to its own process '"
                        + process + "'; recursion is not supported");
            }
            if (!seen.add(process)) {
                throw validation(field + "/process", "agent node '" + nodeId + "' delegates to '" + process
                        + "' more than once");
            }
            List<String> outputs = new ArrayList<>();
            entry.path("outputs").forEach(output -> outputs.add(output.asText("").strip()));
            if (!entry.path("outputs").isArray() || outputs.isEmpty()) {
                throw validation(field + "/outputs", "agent node '" + nodeId + "' delegate '" + process
                        + "' declares no outputs; name the child variables the agent may read back");
            }
            for (String output : outputs) {
                if (!VARIABLE.matcher(output).matches()) {
                    throw validation(field + "/outputs", "agent node '" + nodeId + "' delegate '" + process
                            + "' output '" + output + "' is not a variable name");
                }
            }
            String approval = entry.path("approval").asText("none");
            if (!approval.equals("none") && !approval.equals("required")) {
                throw validation(field + "/approval", "agent node '" + nodeId + "' delegate '" + process
                        + "' approval must be 'required' or 'none'");
            }
            List<String> approvers = new ArrayList<>();
            entry.path("approvers").forEach(group -> approvers.add(group.asText("").strip()));
            if (approvers.stream().anyMatch(String::isEmpty)) {
                throw validation(field + "/approvers", "agent node '" + nodeId + "' delegate '" + process
                        + "' approvers has an empty group");
            }
            if (approval.equals("required") && approvers.isEmpty()) {
                throw new BpmnValidationException(List.of(new BpmnValidationIssue(
                        com.abada.engine.tools.ToolRegistryService.APPROVERS_CODE, ValidationSeverity.ERROR,
                        "agent node '" + nodeId + "' delegate '" + process + "' requires approval but nobody may"
                                + " approve it", null, nodeId, LANGUAGE_VERSION, null,
                        "Add approvers: [<group>] to the delegate", field + "/approvers")));
            }
            if (!approvers.isEmpty() && approval.equals("none")) {
                throw validation(field + "/approvers", "agent node '" + nodeId + "' delegate '" + process
                        + "' names approvers but approval is 'none'");
            }
            Integer maxDepth = null;
            if (entry.has("max_depth")) {
                JsonNode depth = entry.path("max_depth");
                if (!depth.isIntegralNumber() || depth.asInt() < 1 || depth.asInt() > MAX_CALL_DEPTH) {
                    throw validation(field + "/max_depth", "agent node '" + nodeId + "' delegate '" + process
                            + "' max_depth must be an integer between 1 and " + MAX_CALL_DEPTH);
                }
                maxDepth = depth.asInt();
            }
            String description = entry.hasNonNull("description") ? entry.path("description").asText().strip() : null;
            parsed.add(new DelegationMeta(nodeId, process, outputs, approval.equals("required"), approvers,
                    description == null || description.isEmpty() ? null : description, maxDepth));
        }
        return parsed;
    }

    /** {@code loop: { max_iterations, on_exhausted }} on the node a cycle returns to. */
    private static LoopMeta parseLoop(JsonNode node, String nodeId, String type, Map<String, JsonNode> nodesById) {
        if ("webhook".equals(type) || "end".equals(type)) {
            throw validation("loop", type + " node '" + nodeId + "' cannot be a loop step");
        }
        JsonNode loop = node.path("loop");
        if (!loop.isObject()) {
            throw validation("loop", "node '" + nodeId + "' loop must be a mapping with max_iterations");
        }
        JsonNode max = loop.path("max_iterations");
        if (!max.canConvertToInt() || !max.isIntegralNumber() || max.asInt() < LoopMeta.MIN_ITERATIONS
                || max.asInt() > LoopMeta.MAX_ITERATIONS) {
            throw validation("loop", "node '" + nodeId + "' loop.max_iterations must be an integer between "
                    + LoopMeta.MIN_ITERATIONS + " and " + LoopMeta.MAX_ITERATIONS);
        }
        String onExhausted = loop.hasNonNull("on_exhausted") ? loop.path("on_exhausted").asText() : null;
        if (onExhausted != null && !nodesById.containsKey(onExhausted)) {
            throw validation("loop", "node '" + nodeId + "' loop.on_exhausted target '" + onExhausted
                    + "' is not a declared node");
        }
        return new LoopMeta(nodeId, max.asInt(), onExhausted);
    }

    private AgentWorkDescriptor parseAgentWork(JsonNode node, String nodeId, String nodePointer,
            List<BpmnValidationIssue> warnings) {
        String profile = node.path("profile").asText("abada.agent/v1");
        if (!"abada.agent/v1".equals(profile)) {
            throw validation("profile", "agent node '" + nodeId + "' declares unsupported profile '" + profile + "'");
        }
        double confidence = node.path("confidence_threshold").asDouble(0.0);
        if (confidence < 0 || confidence > 100) {
            throw validation("confidence_threshold", "agent node '" + nodeId + "' confidence_threshold must be between 0 and 100");
        }
        double temperature = node.path("temperature").asDouble(0.2);
        if (temperature < 0 || temperature > 2) {
            throw validation("temperature", "agent node '" + nodeId + "' temperature must be between 0 and 2");
        }
        int maxTokens = node.path("max_tokens").asInt(2048);
        long timeoutMs = node.path("timeout_ms").asLong(60_000L);
        int maxAttempts = node.path("max_attempts").asInt(3);
        long retryBackoffMs = node.path("retry_backoff_ms").asLong(2_000L);
        if (maxTokens < 1 || maxTokens > 1_000_000 || timeoutMs < 1 || timeoutMs > 3_600_000
                || maxAttempts < 1 || maxAttempts > 20 || retryBackoffMs < 0 || retryBackoffMs > 3_600_000) {
            throw validation("agent node '" + nodeId + "' declares invalid execution limits");
        }
        Map<String, String> inputs = new LinkedHashMap<>();
        JsonNode rawInputs = node.path("inputs");
        if (rawInputs.isObject()) {
            rawInputs.fields().forEachRemaining(entry -> inputs.put(entry.getKey(), entry.getValue().asText()));
        } else if (!rawInputs.isMissingNode() && !rawInputs.isNull()) {
            throw validation("inputs", "agent node '" + nodeId + "' inputs must be a mapping");
        }
        String prompt = node.path("prompt").asText("");
        Set<String> references = promptReferences(prompt, nodeId);
        if (inputs.isEmpty()) {
            // Default-deny: an agent receives only the data its prompt names.
            references.forEach(path -> inputs.put(path, "${" + path + "}"));
        } else {
            for (String path : references) {
                boolean covered = inputs.keySet().stream()
                        .anyMatch(name -> path.equals(name) || path.startsWith(name + "."));
                if (!covered) {
                    throw validation("prompt", "agent node '" + nodeId + "' prompt references '${" + path
                            + "}' which is not a declared input; add it to 'inputs' or remove 'inputs' to derive them");
                }
            }
        }
        Map<String, Object> outputSchema = Map.of();
        if (node.path("output_schema").isObject()) {
            outputSchema = yamlMapper.convertValue(node.path("output_schema"), Map.class);
        }
        outputSchema = withRouteContract(outputSchema, node.path("routes"), nodeId);
        if (!outputSchema.isEmpty()) {
            String problem = com.abada.engine.core.agent.AgentOutputValidator.schemaProblem(outputSchema);
            if (problem != null) {
                throw validation("output_schema", "agent node '" + nodeId + "' output_schema is not a valid JSON Schema: " + problem);
            }
        }
        List<String> tools = new ArrayList<>();
        Map<String, ToolPolicy> toolPolicies = new LinkedHashMap<>();
        JsonNode rawTools = node.path("tools");
        if (rawTools.isArray()) {
            for (int index = 0; index < rawTools.size(); index++) {
                JsonNode entry = rawTools.get(index);
                String field = "tools/" + index;
                String ref;
                if (entry.isTextual()) {
                    ref = entry.asText().strip();
                } else if (entry.isObject()) {
                    ref = entry.path("ref").asText("").strip();
                    if (!isToolRef(ref)) {
                        throw validation(field + "/ref", "agent node '" + nodeId
                                + "' tool entries in object form need ref: <server>/<tool>");
                    }
                    ToolPolicy policy = ToolPolicy.fromWire(entry.path("policy").asText(null));
                    JsonNode approvers = entry.path("approvers");
                    boolean hasApprovers = !approvers.isMissingNode() && !approvers.isNull();
                    if (policy == null && (entry.has("policy") || !hasApprovers)) {
                        throw validation(field + "/policy", "agent node '" + nodeId + "' tool '" + ref
                                + "' policy must be read, write or approval_required");
                    }
                    if (hasApprovers) {
                        if (!approvers.isArray() || approvers.isEmpty()) {
                            throw validation(field + "/approvers", "agent node '" + nodeId + "' tool '" + ref
                                    + "' approvers must be a non-empty list of groups");
                        }
                        for (JsonNode group : approvers) {
                            if (!group.isTextual() || group.asText().isBlank()) {
                                throw validation(field + "/approvers", "agent node '" + nodeId + "' tool '" + ref
                                        + "' approvers has an empty group");
                            }
                        }
                        if (policy != null && policy != ToolPolicy.APPROVAL_REQUIRED) {
                            throw validation(field + "/approvers", "agent node '" + nodeId + "' tool '" + ref
                                    + "' names approvers but is not approval_required");
                        }
                    }
                    if (policy != null) toolPolicies.put(ref, policy);
                } else {
                    throw validation(field, "agent node '" + nodeId
                            + "' tools entries must be <server>/<tool> or { ref, policy, approvers }");
                }
                if (ref.isEmpty()) {
                    throw validation(field, "agent node '" + nodeId + "' declares an empty tool");
                }
                if (tools.contains(ref)) {
                    throw validation(field, "agent node '" + nodeId + "' lists tool '" + ref + "' more than once");
                }
                if (ref.contains("/") && !isToolRef(ref)) {
                    throw validation(field, "agent node '" + nodeId + "' tool '" + ref
                            + "' must be <server>/<tool>");
                }
                if (!ref.contains("/")) {
                    String message = "agent node '" + nodeId + "' names tool '" + ref + "' without a server: use"
                            + " <server>/<tool> from a project tool server";
                    if (enforceDeploymentPolicy) {
                        // Since 1.1.0 a deployment refuses it. Definitions already deployed reload unchanged.
                        throw BpmnValidationException.single(new BpmnValidationIssue(TOOL_ADVISORY_CODE,
                                ValidationSeverity.ERROR, message, null, nodeId, LANGUAGE_VERSION, null, null, field));
                    }
                    warnings.add(new BpmnValidationIssue(TOOL_ADVISORY_CODE, ValidationSeverity.WARNING,
                            message + " (advisory only and never executed; refused by new deployments)",
                            null, nodeId, LANGUAGE_VERSION, null, null, nodePointer + "/" + field));
                }
                tools.add(ref);
            }
        } else if (!rawTools.isMissingNode() && !rawTools.isNull()) {
            throw validation("tools", "agent node '" + nodeId + "' tools must be a list");
        }
        String model = node.path("model").asText(null);
        if (model != null && !model.isBlank() && !allowedAgentModels.isEmpty()
                && !allowedAgentModels().contains(model.strip())) {
            throw validation("model", "agent node '" + nodeId + "' declares model '" + model.strip()
                    + "' which is not on the allowed model list ("
                    + String.join(", ", allowedAgentModels) + ") nor listed by a configured provider");
        }
        List<String> fallbackModels = new ArrayList<>();
        JsonNode rawFallbacks = node.path("fallback_models");
        if (rawFallbacks.isArray()) {
            for (JsonNode fallback : rawFallbacks) {
                String candidate = fallback.asText("").strip();
                if (candidate.isEmpty()) {
                    throw validation("fallback_models", "agent node '" + nodeId + "' declares an empty fallback model");
                }
                if (candidate.equals(model == null ? null : model.strip()) || fallbackModels.contains(candidate)) {
                    throw validation("fallback_models", "agent node '" + nodeId + "' lists model '" + candidate
                            + "' more than once across model and fallback_models");
                }
                if (!allowedAgentModels.isEmpty() && !allowedAgentModels().contains(candidate)) {
                    throw validation("fallback_models", "agent node '" + nodeId + "' declares fallback model '"
                            + candidate + "' which is not on the allowed model list ("
                            + String.join(", ", allowedAgentModels) + ") nor listed by a configured provider");
                }
                fallbackModels.add(candidate);
            }
            if (fallbackModels.size() > MAX_FALLBACK_MODELS) {
                throw validation("fallback_models", "agent node '" + nodeId + "' declares more than "
                        + MAX_FALLBACK_MODELS + " fallback models");
            }
        } else if (!rawFallbacks.isMissingNode() && !rawFallbacks.isNull()) {
            throw validation("fallback_models", "agent node '" + nodeId + "' fallback_models must be a list");
        }
        Map<String, String> files = parseAgentFiles(node, nodeId, inputs);
        Integer maxFiles = parseMaxFiles(node, nodeId, files);
        return new AgentWorkDescriptor(profile, model,
                prompt, inputs,
                node.path("result_variable").asText(nodeId + "_result"), outputSchema, tools,
                confidence, temperature, maxTokens, timeoutMs, maxAttempts, retryBackoffMs, fallbackModels,
                toolPolicies, List.of(), Map.of(), parseLimits(node, nodeId, tools), List.of(), files, maxFiles,
                List.of());
    }

    /** S15: the most file names one agent node may declare, and the bounds of {@code max_files}. */
    static final int MAX_AGENT_FILE_NAMES = 10;
    static final int MAX_AGENT_FILES = 20;
    private static final java.util.regex.Pattern AGENT_FILE_NAME =
            java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");

    /**
     * {@code files}: name -> CEL expression giving a file reference or a list of them.
     * Default-deny: only these files reach a model; a reference listed in {@code inputs}
     * still travels as metadata text. Expressions are compiled by the deployment policy
     * check; here the shape, the names and clashes with {@code inputs}.
     */
    private Map<String, String> parseAgentFiles(JsonNode node, String nodeId, Map<String, String> inputs) {
        JsonNode raw = node.path("files");
        if (raw.isMissingNode() || raw.isNull()) return Map.of();
        if (!raw.isObject()) {
            throw validation("files", "agent node '" + nodeId + "' files must map names to expressions");
        }
        Map<String, String> files = new LinkedHashMap<>();
        var entries = raw.fields();
        while (entries.hasNext()) {
            var entry = entries.next();
            String name = entry.getKey();
            String field = "files/" + name;
            if (!AGENT_FILE_NAME.matcher(name).matches()) {
                throw validation(field, "agent node '" + nodeId + "' file name '" + name
                        + "' must be letters, digits and underscores, starting with a letter or underscore");
            }
            if (inputs.containsKey(name)) {
                throw validation(field, "agent node '" + nodeId + "' declares '" + name
                        + "' both in inputs and in files; a name is either data or a file");
            }
            if (!entry.getValue().isTextual() || entry.getValue().asText().isBlank()) {
                throw validation(field, "agent node '" + nodeId + "' file '" + name
                        + "' needs an expression giving a file reference or a list of them");
            }
            files.put(name, entry.getValue().asText().strip());
        }
        if (files.isEmpty()) {
            throw validation("files", "agent node '" + nodeId + "' files is empty; remove it or name a file");
        }
        if (files.size() > MAX_AGENT_FILE_NAMES) {
            throw validation("files", "agent node '" + nodeId + "' declares more than " + MAX_AGENT_FILE_NAMES
                    + " file names");
        }
        return files;
    }

    private Integer parseMaxFiles(JsonNode node, String nodeId, Map<String, String> files) {
        if (!node.has("max_files")) return files.isEmpty() ? null : AgentWorkDescriptor.DEFAULT_MAX_FILES;
        JsonNode raw = node.path("max_files");
        if (!raw.canConvertToInt() || !raw.isIntegralNumber() || raw.asInt() < 1 || raw.asInt() > MAX_AGENT_FILES) {
            throw validation("max_files", "agent node '" + nodeId + "' max_files must be an integer between 1 and "
                    + MAX_AGENT_FILES);
        }
        if (files.isEmpty()) {
            throw validation("max_files", "agent node '" + nodeId + "' sets max_files but declares no files");
        }
        return raw.asInt();
    }

    /**
     * {@code max_turns} (1–32, default 8), {@code max_tokens_total} (default
     * 50 000 only when the node binds tools) and {@code budget_usd} (optional).
     */
    private static com.abada.engine.core.model.AgentLimits parseLimits(JsonNode node, String nodeId,
            List<String> tools) {
        int turns = com.abada.engine.core.model.AgentLimits.DEFAULT_MAX_TURNS;
        if (node.has("max_turns")) {
            JsonNode raw = node.path("max_turns");
            if (!raw.isIntegralNumber() || raw.asInt() < 1 || raw.asInt() > com.abada.engine.core.model.AgentLimits.MAX_TURNS) {
                throw validation("max_turns", "agent node '" + nodeId + "' max_turns must be an integer between 1 and "
                        + com.abada.engine.core.model.AgentLimits.MAX_TURNS);
            }
            turns = raw.asInt();
        }
        Long tokens = tools.stream().anyMatch(AplParser::isToolRef)
                ? com.abada.engine.core.model.AgentLimits.DEFAULT_MAX_TOKENS_TOTAL : null;
        if (node.has("max_tokens_total")) {
            JsonNode raw = node.path("max_tokens_total");
            if (!raw.isIntegralNumber() || raw.asLong() < 1 || raw.asLong() > 100_000_000L) {
                throw validation("max_tokens_total", "agent node '" + nodeId
                        + "' max_tokens_total must be an integer between 1 and 100000000");
            }
            tokens = raw.asLong();
        }
        java.math.BigDecimal budget = null;
        if (node.has("budget_usd")) {
            JsonNode raw = node.path("budget_usd");
            if (!raw.isNumber() || raw.decimalValue().signum() <= 0 || raw.decimalValue().compareTo(java.math.BigDecimal.valueOf(100_000)) > 0) {
                throw validation("budget_usd", "agent node '" + nodeId + "' budget_usd must be a number above 0 (at most 100000)");
            }
            budget = raw.decimalValue();
        }
        return new com.abada.engine.core.model.AgentLimits(turns, tokens, budget);
    }

    /** {@code tools:} names without a server (rc.x): refused by a deployment since 1.1.0, advisory when reloaded. */
    public static final String TOOL_ADVISORY_CODE = "ABADA-APL-TOOL-001";

    private static final java.util.regex.Pattern TOOL_REF =
            java.util.regex.Pattern.compile("[a-z][a-z0-9_-]{0,63}/[A-Za-z0-9_.-]{1,128}");

    /** A resolvable tool reference: {@code <server>/<tool>}. */
    public static boolean isToolRef(String value) {
        return value != null && TOOL_REF.matcher(value).matches();
    }

    /** Fallback models an agent node may declare: tried in order only when the model before is unavailable. */
    public static final int MAX_FALLBACK_MODELS = 3;

    /**
     * {@code sla_hours} (alias {@code slaHours}) and {@code escalate_to} of a
     * human task: after that many hours the open task is escalated in place.
     */
    private static TaskMeta withSla(TaskMeta task, JsonNode node, String nodeId) {
        JsonNode sla = node.has("sla_hours") ? node.path("sla_hours") : node.path("slaHours");
        if (!sla.isMissingNode() && !sla.isNull()) {
            if (!sla.isNumber() || sla.asDouble() <= 0 || sla.asDouble() > 8760) {
                throw validation("sla_hours", "node '" + nodeId + "' sla_hours must be a number of hours between 0 and 8760");
            }
            task.setSlaHours(sla.asDouble());
        }
        JsonNode escalateTo = node.path("escalate_to");
        if (!escalateTo.isMissingNode() && !escalateTo.isNull()) {
            if (task.getSlaHours() == null) {
                throw validation("escalate_to", "node '" + nodeId + "' declares escalate_to without sla_hours");
            }
            if (!escalateTo.isArray() || escalateTo.isEmpty()) {
                throw validation("escalate_to", "node '" + nodeId + "' escalate_to must be a non-empty list of groups");
            }
            List<String> groups = new ArrayList<>();
            for (JsonNode group : escalateTo) {
                String value = group.asText("").strip();
                if (value.isEmpty()) {
                    throw validation("escalate_to", "node '" + nodeId + "' escalate_to has an empty group");
                }
                groups.add(value);
            }
            task.setEscalateTo(groups);
        }
        return task;
    }

    private static List<DecisionTableMeta.DecisionTableInput> parseInputs(JsonNode node, String nodeId) {
        JsonNode inputs = node.path("inputs");
        List<DecisionTableMeta.DecisionTableInput> result = new ArrayList<>();
        Set<String> names = new HashSet<>();
        if (inputs.isArray()) {
            for (JsonNode input : inputs) {
                String name = input.path("name").asText(null);
                if (name == null || name.isBlank() || !names.add(name)) {
                    throw validation("inputs", "decision-table node '" + nodeId
                            + "' has a missing or duplicate input name");
                }
                String expr = input.path("expr").asText(null);
                result.add(new DecisionTableMeta.DecisionTableInput(name,
                        expr == null || expr.isBlank() ? null : expr));
            }
        } else if (inputs.isObject()) {
            inputs.fields().forEachRemaining(entry ->
                    result.add(new DecisionTableMeta.DecisionTableInput(entry.getKey(), entry.getValue().asText())));
        } else if (!inputs.isMissingNode() && !inputs.isNull()) {
            throw validation("inputs", "decision-table node '" + nodeId + "' declares invalid inputs");
        }
        return result;
    }

    private static List<DecisionTableMeta.DecisionTableRule> parseRules(JsonNode node, String nodeId) {
        JsonNode rules = node.path("rules");
        List<DecisionTableMeta.DecisionTableRule> result = new ArrayList<>();
        for (JsonNode rule : rules) {
            boolean otherwise = false;
            Map<String, Object> outputs = new LinkedHashMap<>();
            JsonNode otherwiseNode = rule.path("otherwise");
            if (otherwiseNode.isObject()) {
                otherwise = true;
                outputs = readOutputs(otherwiseNode.path("then").isMissingNode()
                        ? otherwiseNode : otherwiseNode.path("then"), nodeId);
            } else if (otherwiseNode.asBoolean(false)) {
                otherwise = true;
                if (rule.has("then")) {
                    outputs = readOutputs(rule.path("then"), nodeId);
                }
            } else if (rule.has("then")) {
                outputs = readOutputs(rule.path("then"), nodeId);
            }
            String when = rule.path("when").asText(null);
            if (when == null && !otherwise) {
                throw validation("rules", "decision-table node '" + nodeId
                        + "' rule must declare 'when' or 'otherwise: true'");
            }
            result.add(new DecisionTableMeta.DecisionTableRule(
                    when == null || when.isBlank() ? null : when, otherwise, outputs));
        }
        return result;
    }

    private static Map<String, Object> readOutputs(JsonNode outputsNode, String nodeId) {
        Map<String, Object> outputs = new LinkedHashMap<>();
        if (!outputsNode.isObject()) {
            throw validation("rules", "decision-table node '" + nodeId + "' rule 'then' must be an output map");
        }
        outputsNode.fields().forEachRemaining(entry -> outputs.put(entry.getKey(), scalar(entry.getValue())));
        return outputs;
    }

    private static Object scalar(JsonNode value) {
        if (value == null || value.isNull()) return null;
        if (value.isBoolean()) return value.asBoolean();
        if (value.isIntegralNumber()) return value.asLong();
        if (value.isFloatingPointNumber()) return value.asDouble();
        return value.asText();
    }

    private static String flowIdFor(String sourceId, String targetId, Set<String> used) {
        String base = "Flow_" + sourceId + "_" + targetId;
        String candidate = base;
        for (int suffix = 1; used.contains(candidate); suffix++) {
            candidate = base + "_" + suffix;
        }
        used.add(candidate);
        return candidate;
    }

    /**
     * Reserved node-id suffix. Until 1.1 outcome routes compiled to a synthetic
     * gateway with this suffix; they are boundaries now, and the suffix stays
     * reserved so stored definitions and history never clash with a node id.
     */
    public static final String OUTCOME_GATEWAY_SUFFIX = "__outcome";
    public static final String OUTCOME_OK = "OK";
    public static final String OUTCOME_LOW_CONFIDENCE = "LOW_CONFIDENCE";
    public static final String OUTCOME_INVALID_OUTPUT = "INVALID_OUTPUT";
    public static final String OUTCOME_ERROR = "ERROR";
    public static final String OUTCOME_TIMEOUT = "TIMEOUT";

    private static final java.util.regex.Pattern PROMPT_REFERENCE =
            java.util.regex.Pattern.compile("\\$\\{([^}]*)}");
    private static final java.util.regex.Pattern VARIABLE_PATH =
            java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*");

    /** Process variable holding a routed node's outcome (OK, LOW_CONFIDENCE, INVALID_OUTPUT, ERROR). */
    public static String outcomeVariable(String nodeId) {
        return nodeId.replaceAll("[^A-Za-z0-9_]", "_") + "_outcome";
    }

    /** Process variable holding the BPMN error code reported for a routed node. */
    public static String errorCodeVariable(String nodeId) {
        return nodeId.replaceAll("[^A-Za-z0-9_]", "_") + "_error_code";
    }

    /** Process variable holding how many times a loop step has been entered in the current pass (1-based). */
    public static String iterationVariable(String nodeId) {
        return nodeId.replaceAll("[^A-Za-z0-9_]", "_") + "_iteration";
    }

    /** Process variable holding (truncated) raw output rejected by the agent output contract. */
    public static String rawOutputVariable(String nodeId) {
        return nodeId.replaceAll("[^A-Za-z0-9_]", "_") + "_raw_output";
    }

    private static Set<String> promptReferences(String prompt, String nodeId) {
        Set<String> references = new java.util.LinkedHashSet<>();
        java.util.regex.Matcher matcher = PROMPT_REFERENCE.matcher(prompt == null ? "" : prompt);
        while (matcher.find()) {
            String path = matcher.group(1).strip();
            if (!VARIABLE_PATH.matcher(path).matches()) {
                throw validation("prompt", "agent node '" + nodeId + "' prompt placeholder '${" + matcher.group(1)
                        + "}' must be a variable path such as ${lead.companySize}");
            }
            references.add(path);
        }
        return references;
    }

    /**
     * Compiles the boundary routes of wait-state nodes: {@code on_low_confidence}
     * and {@code on_invalid_output} (agent), {@code on_error} and
     * {@code on_timeout} (agent, engine-task, human-input, approval-gate). Each
     * becomes a {@link BoundaryMeta} plus a boundary flow from the node to its
     * target; the engine takes that flow only when the boundary fires, so the
     * node's {@code next} stays its only normal exit.
     */
    private static void addBoundaries(Map<String, JsonNode> nodesById, Map<String, String> pointerById,
            List<SequenceFlow> flows, Set<String> flowIds, List<BoundaryMeta> boundaries,
            Map<String, List<AgentRouteMeta>> agentRoutes, List<BpmnValidationIssue> errors) {
        for (Map.Entry<String, JsonNode> entry : nodesById.entrySet()) {
            try {
                addBoundary(entry.getKey(), entry.getValue(), nodesById, flows, flowIds, boundaries, agentRoutes);
            } catch (BpmnValidationException exception) {
                errors.addAll(locate(exception, entry.getKey(), pointerById.get(entry.getKey())));
            }
        }
    }

    /** Error code of a malformed {@code reviewed_by} (E14). */
    public static final String REVIEW_CODE = "ABADA-APL-REVIEW-001";

    /**
     * {@code reviewed_by: { node, accept }} on an agent: the node must be a
     * human step with outcomes, reachable from the agent, and {@code accept}
     * one of its outcomes. Metadata only; routing is untouched.
     */
    private static void parseReviews(Map<String, JsonNode> nodesById, Map<String, String> pointerById,
            List<SequenceFlow> flows, Map<String, TaskMeta> userTasks, Map<String, ReviewedByMeta> reviews,
            List<BpmnValidationIssue> errors) {
        for (Map.Entry<String, JsonNode> entry : nodesById.entrySet()) {
            String agentId = entry.getKey();
            JsonNode node = entry.getValue();
            if (!node.has("reviewed_by")) continue;
            String base = pointerById.get(agentId) + "/reviewed_by";
            if (!"agent".equals(node.path("type").asText())) {
                errors.add(reviewIssue(base, agentId, "node '" + agentId
                        + "' declares 'reviewed_by', which only agent nodes support"));
                continue;
            }
            JsonNode declared = node.path("reviewed_by");
            String reviewId = declared.path("node").asText("");
            String accept = declared.path("accept").asText("");
            TaskMeta review = userTasks.get(reviewId);
            if (review == null) {
                errors.add(reviewIssue(base + "/node", agentId, "agent '" + agentId + "' is reviewed_by '"
                        + reviewId + "', which is not a human-input node"));
            } else if (review.getOutcomes().isEmpty()) {
                errors.add(reviewIssue(base + "/node", agentId, "review node '" + reviewId
                        + "' declares no outcomes, so an override cannot be told from an acceptance"));
            } else if (review.getOutcome(accept) == null) {
                errors.add(reviewIssue(base + "/accept", agentId, "'" + accept + "' is not an outcome of review node '"
                        + reviewId + "'; expected one of "
                        + review.getOutcomes().stream().map(com.abada.engine.core.model.OutcomeMeta::name).toList()));
            } else if (!reaches(flows, agentId, reviewId)) {
                errors.add(reviewIssue(base + "/node", agentId, "review node '" + reviewId
                        + "' is not reachable from agent '" + agentId + "'"));
            } else {
                reviews.put(agentId, new ReviewedByMeta(agentId, reviewId, accept));
            }
        }
    }

    private static BpmnValidationIssue reviewIssue(String path, String elementId, String message) {
        return new BpmnValidationIssue(REVIEW_CODE, ValidationSeverity.ERROR, message,
                null, elementId, LANGUAGE_VERSION, null, null, path);
    }

    private static boolean reaches(List<SequenceFlow> flows, String from, String to) {
        Set<String> seen = new java.util.HashSet<>();
        java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>(List.of(from));
        while (!queue.isEmpty()) {
            String current = queue.poll();
            if (!seen.add(current)) continue;
            for (SequenceFlow flow : flows) {
                if (!flow.getSourceRef().equals(current)) continue;
                if (flow.getTargetRef().equals(to)) return true;
                queue.add(flow.getTargetRef());
            }
        }
        return false;
    }

    private static final Set<String> BOUNDARY_TYPES = Set.of("agent", "engine-task", "human-input", "approval-gate",
            "call-process", "for-each");

    private static void addBoundary(String nodeId, JsonNode node, Map<String, JsonNode> nodesById,
            List<SequenceFlow> flows, Set<String> flowIds, List<BoundaryMeta> boundaries,
            Map<String, List<AgentRouteMeta>> agentRoutes) {
        String type = node.path("type").asText();
        boolean agent = "agent".equals(type);
        List<BoundaryMeta> declared = new ArrayList<>();
        if (agent) {
            declared.add(boundary(nodesById, nodeId, node.path("on_invalid_output"), "on_invalid_output",
                    BoundaryMeta.Kind.INVALID_OUTPUT, null, null));
            declared.add(boundary(nodesById, nodeId, node.path("on_low_confidence"), "on_low_confidence",
                    BoundaryMeta.Kind.LOW_CONFIDENCE, null, null));
        } else {
            for (String field : List.of("on_invalid_output", "on_low_confidence")) {
                if (node.has(field)) {
                    throw validation(field, "node '" + nodeId + "' declares '" + field + "', which only agent nodes support");
                }
            }
        }
        for (String field : List.of("on_error", "on_timeout")) {
            if (present(node.path(field)) && !BOUNDARY_TYPES.contains(type)) {
                throw validation(field, "node '" + nodeId + "' declares '" + field
                        + "', which only agent, engine-task, human-input and call-process nodes support");
            }
        }
        JsonNode onError = node.path("on_error");
        if (present(onError)) {
            if (onError.isTextual()) {
                declared.add(boundary(nodesById, nodeId, onError, "on_error", BoundaryMeta.Kind.ERROR, null, null));
            } else if (onError.isArray()) {
                List<BoundaryMeta> catchAll = new ArrayList<>();
                Set<String> codes = new HashSet<>();
                for (JsonNode rule : onError) {
                    String code = rule.path("code").asText(null);
                    if (code != null && !code.matches("[A-Za-z0-9_.:-]{1,128}")) {
                        throw validation("on_error", "node '" + nodeId + "' on_error code '" + code + "' is not a valid error code");
                    }
                    if (code != null && !codes.add(code)) {
                        throw validation("on_error", "node '" + nodeId + "' declares on_error code '" + code + "' twice");
                    }
                    BoundaryMeta route = boundary(nodesById, nodeId, rule.path("then"), "on_error.then",
                            BoundaryMeta.Kind.ERROR, code, null);
                    (code == null ? catchAll : declared).add(route);
                }
                if (catchAll.size() > 1) {
                    throw validation("on_error", "node '" + nodeId + "' declares more than one on_error rule without a code");
                }
                // Code-specific rules are matched first; the catch-all comes last.
                declared.addAll(catchAll);
            } else {
                throw validation("on_error", "node '" + nodeId + "' on_error must be a node id or a list of {code, then}");
            }
        }
        JsonNode onTimeout = node.path("on_timeout");
        if (present(onTimeout)) {
            if (!onTimeout.isObject()) {
                throw validation("on_timeout", "node '" + nodeId + "' on_timeout must be a mapping with 'after' and 'then'");
            }
            declared.add(boundary(nodesById, nodeId, onTimeout.path("then"), "on_timeout.then",
                    BoundaryMeta.Kind.TIMEOUT, null, timeoutAfter(onTimeout.path("after"), nodeId)));
        }
        boolean decides = present(node.path("outcomes"));
        if (decides) {
            if (!"human-input".equals(type) && !"approval-gate".equals(type)) {
                throw validation("outcomes", "node '" + nodeId + "' declares 'outcomes', which only human-input nodes support");
            }
            if (node.hasNonNull("next")) {
                throw validation("next", "node '" + nodeId + "' declares both 'next' and 'outcomes'; "
                        + "with outcomes every exit is an outcome's 'next'");
            }
            for (com.abada.engine.core.model.OutcomeMeta outcome : parseOutcomes(node, nodeId, nodesById)) {
                declared.add(new BoundaryMeta("outcome:" + outcome.name(), nodeId, BoundaryMeta.Kind.OUTCOME,
                        outcome.name(), null, outcome.target()));
            }
        }
        boolean routes = present(node.path("routes"));
        if (routes) {
            if (!agent) {
                throw validation("routes", "node '" + nodeId + "' declares 'routes', which only agent nodes support");
            }
            if (node.hasNonNull("next")) {
                throw validation("next", "agent node '" + nodeId + "' declares both 'next' and 'routes'; "
                        + "with routes every exit is a route's 'next'");
            }
            List<AgentRouteMeta> parsed = parseRoutes(node, nodeId, nodesById);
            for (AgentRouteMeta route : parsed) {
                declared.add(new BoundaryMeta("route:" + route.name(), nodeId, BoundaryMeta.Kind.ROUTE,
                        route.name(), null, route.target()));
            }
            agentRoutes.put(nodeId, parsed);
            decides = true;
        }
        declared.removeIf(Objects::isNull);
        if (declared.isEmpty()) return;
        if (!decides && flows.stream().noneMatch(flow -> flow.getSourceRef().equals(nodeId))) {
            throw validation("node '" + nodeId + "' declares boundary routes but no 'next'");
        }
        for (BoundaryMeta route : declared) {
            flows.add(new SequenceFlow(flowIdFor(nodeId, route.target(), flowIds), nodeId, route.target(), null,
                    null, false, route.id()));
            boundaries.add(route);
        }
    }

    /**
     * {@code outcomes: { <name>: { next, comment: required|optional } }} of a
     * human task: the decisions a reviewer chooses from, each with its own exit.
     */
    static List<com.abada.engine.core.model.OutcomeMeta> parseOutcomes(JsonNode node, String nodeId,
            Map<String, JsonNode> nodesById) {
        JsonNode outcomes = node.path("outcomes");
        if (!present(outcomes)) return List.of();
        if (!outcomes.isObject()) {
            throw validation("outcomes", "node '" + nodeId + "' outcomes must be a mapping of outcome name to {next, comment}");
        }
        if (outcomes.size() < com.abada.engine.core.model.OutcomeMeta.MIN_OUTCOMES
                || outcomes.size() > com.abada.engine.core.model.OutcomeMeta.MAX_OUTCOMES) {
            throw validation("outcomes", "node '" + nodeId + "' must declare between "
                    + com.abada.engine.core.model.OutcomeMeta.MIN_OUTCOMES + " and "
                    + com.abada.engine.core.model.OutcomeMeta.MAX_OUTCOMES + " outcomes");
        }
        List<com.abada.engine.core.model.OutcomeMeta> parsed = new ArrayList<>();
        var names = outcomes.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            if (!name.matches(com.abada.engine.core.model.OutcomeMeta.NAME_PATTERN)) {
                throw validation("outcomes", "node '" + nodeId + "' outcome '" + name
                        + "' must be lowercase letters, digits and underscores, starting with a letter (max 32)");
            }
            JsonNode outcome = outcomes.path(name);
            if (!outcome.isObject()) {
                throw validation("outcomes", "node '" + nodeId + "' outcome '" + name + "' must be a mapping with 'next'");
            }
            String target = outcome.path("next").asText(null);
            if (target == null || target.isBlank()) {
                throw validation("outcomes", "node '" + nodeId + "' outcome '" + name + "' declares no 'next'");
            }
            if (!nodesById.containsKey(target)) {
                throw validation("outcomes", "node '" + nodeId + "' outcome '" + name + "' next '" + target
                        + "' is not a declared node");
            }
            String comment = outcome.path("comment").asText("optional");
            if (!comment.equals("required") && !comment.equals("optional")) {
                throw validation("outcomes", "node '" + nodeId + "' outcome '" + name
                        + "' comment must be 'required' or 'optional'");
            }
            parsed.add(new com.abada.engine.core.model.OutcomeMeta(name, comment.equals("required"), target));
        }
        return parsed;
    }

    /**
     * The output contract of a routing agent: its result must name one of the
     * declared routes in a required {@code route} property, described for the
     * model. Merged into an object {@code output_schema}, or the whole contract
     * when the node declares none. Route shapes are checked by
     * {@link #parseRoutes}; here only well-formed entries are read.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> withRouteContract(Map<String, Object> outputSchema, JsonNode routes, String nodeId) {
        if (!routes.isObject() || routes.isEmpty()) return outputSchema;
        List<String> names = new ArrayList<>();
        StringBuilder description = new StringBuilder("The next step to take. Choose exactly one: ");
        routes.properties().forEach(entry -> {
            names.add(entry.getKey());
            if (names.size() > 1) description.append("; ");
            description.append(entry.getKey()).append(": ").append(entry.getValue().path("description").asText(""));
        });
        Map<String, Object> property = new LinkedHashMap<>();
        property.put("type", "string");
        property.put("enum", List.copyOf(names));
        property.put("description", description.toString());
        Map<String, Object> contract = new LinkedHashMap<>(outputSchema);
        Object type = contract.get("type");
        if (type != null && !"object".equals(type)) {
            throw validation("output_schema", "agent node '" + nodeId + "' declares routes, so its output_schema must"
                    + " describe an object (the engine adds the required 'route' property)");
        }
        contract.put("type", "object");
        Map<String, Object> properties = contract.get("properties") instanceof Map<?, ?> declared
                ? new LinkedHashMap<>((Map<String, Object>) declared) : new LinkedHashMap<>();
        if (properties.containsKey(AgentRouteMeta.RESULT_PROPERTY)) {
            throw validation("output_schema", "agent node '" + nodeId + "' declares routes, so the engine owns the"
                    + " 'route' property; remove it from output_schema");
        }
        properties.put(AgentRouteMeta.RESULT_PROPERTY, property);
        contract.put("properties", properties);
        List<Object> required = contract.get("required") instanceof List<?> declared
                ? new ArrayList<>(declared) : new ArrayList<>();
        required.add(AgentRouteMeta.RESULT_PROPERTY);
        contract.put("required", required);
        return contract;
    }

    /**
     * {@code routes: { <name>: { next, description, when? } }} of an agent node:
     * the next steps its agent may choose from, each with its own exit.
     */
    static List<AgentRouteMeta> parseRoutes(JsonNode node, String nodeId, Map<String, JsonNode> nodesById) {
        JsonNode routes = node.path("routes");
        if (!present(routes)) return List.of();
        if (!routes.isObject()) {
            throw validation("routes", "agent node '" + nodeId + "' routes must be a mapping of route name to"
                    + " {next, description, when}");
        }
        if (routes.size() < AgentRouteMeta.MIN_ROUTES || routes.size() > AgentRouteMeta.MAX_ROUTES) {
            throw validation("routes", "agent node '" + nodeId + "' must declare between " + AgentRouteMeta.MIN_ROUTES
                    + " and " + AgentRouteMeta.MAX_ROUTES + " routes");
        }
        List<AgentRouteMeta> parsed = new ArrayList<>();
        var names = routes.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            String field = "routes/" + name;
            if (!name.matches(com.abada.engine.core.model.OutcomeMeta.NAME_PATTERN)) {
                throw validation("routes", "agent node '" + nodeId + "' route '" + name
                        + "' must be lowercase letters, digits and underscores, starting with a letter (max 32)");
            }
            JsonNode route = routes.path(name);
            if (!route.isObject()) {
                throw validation(field, "agent node '" + nodeId + "' route '" + name
                        + "' must be a mapping with 'next' and 'description'");
            }
            String target = route.path("next").asText(null);
            if (target == null || target.isBlank()) {
                throw validation(field + "/next", "agent node '" + nodeId + "' route '" + name + "' declares no 'next'");
            }
            if (!nodesById.containsKey(target)) {
                throw validation(field + "/next", "agent node '" + nodeId + "' route '" + name + "' next '" + target
                        + "' is not a declared node");
            }
            String description = route.path("description").asText("").strip();
            if (description.isEmpty() || description.length() > AgentRouteMeta.MAX_DESCRIPTION_LENGTH) {
                throw validation(field + "/description", "agent node '" + nodeId + "' route '" + name
                        + "' needs a description of 1 to " + AgentRouteMeta.MAX_DESCRIPTION_LENGTH
                        + " characters: the agent chooses by it");
            }
            String when = route.hasNonNull("when") ? route.path("when").asText().strip() : null;
            if (when != null && when.isEmpty()) {
                throw validation(field + "/when", "agent node '" + nodeId + "' route '" + name + "' has an empty 'when'");
            }
            parsed.add(new AgentRouteMeta(name, description, when, target));
        }
        return parsed;
    }

    /** Process variable holding the route a routing agent took. */
    public static String routeVariable(String nodeId) {
        return nodeId.replaceAll("[^A-Za-z0-9_]", "_") + "_route";
    }

    /** Process variable holding a reviewer's comment on a human task decision. */
    public static String commentVariable(String nodeId) {
        return nodeId.replaceAll("[^A-Za-z0-9_]", "_") + "_comment";
    }

    /** Shortest and longest {@code on_timeout.after}: one second to one year. */
    private static final Duration MIN_TIMEOUT = Duration.ofSeconds(1);
    private static final Duration MAX_TIMEOUT = Duration.ofDays(365);

    private static Duration timeoutAfter(JsonNode after, String nodeId) {
        Duration duration;
        try {
            duration = Duration.parse(after.asText(""));
        } catch (java.time.format.DateTimeParseException exception) {
            throw validation("on_timeout", "node '" + nodeId + "' on_timeout.after must be an ISO-8601 duration such as PT4H or P2D");
        }
        if (duration.compareTo(MIN_TIMEOUT) < 0 || duration.compareTo(MAX_TIMEOUT) > 0) {
            throw validation("on_timeout", "node '" + nodeId + "' on_timeout.after must be between PT1S and P365D");
        }
        return duration;
    }

    private static boolean present(JsonNode value) {
        return value != null && !value.isMissingNode() && !value.isNull();
    }

    private static BoundaryMeta boundary(Map<String, JsonNode> nodesById, String nodeId, JsonNode target,
            String field, BoundaryMeta.Kind kind, String code, Duration after) {
        if (!present(target)) {
            if (kind == BoundaryMeta.Kind.ERROR && field.endsWith(".then")
                    || kind == BoundaryMeta.Kind.TIMEOUT) {
                throw validation(field.split("\\.")[0], "node '" + nodeId + "' declares " + field.split("\\.")[0]
                        + " without a 'then' target");
            }
            return null;
        }
        String targetId = target.asText(null);
        if (targetId == null || targetId.isBlank()) {
            throw validation(field.split("\\.")[0], "node '" + nodeId + "' declares an empty '" + field + "' target");
        }
        if (!nodesById.containsKey(targetId)) {
            throw validation(field.split("\\.")[0], "node '" + nodeId + "' " + field + " target '" + targetId
                    + "' is not a declared node");
        }
        String id = field.split("\\.")[0] + (code == null ? "" : ":" + code);
        return new BoundaryMeta(id, nodeId, kind, code, after, targetId);
    }

    /** Reads a text field by its canonical name, falling back to a legacy alias. */
    private static String textField(JsonNode node, String canonical, String legacy) {
        JsonNode value = node.path(canonical);
        if (value.isMissingNode() || value.isNull()) {
            value = node.path(legacy);
        }
        return value.isMissingNode() || value.isNull() ? null : value.asText(null);
    }
}
