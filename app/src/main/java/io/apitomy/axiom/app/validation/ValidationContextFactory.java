package io.apitomy.axiom.app.validation;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.apitomy.axiom.core.entities.ActionTypeEntity;
import io.apitomy.axiom.core.entities.EventSourceEntity;
import io.apitomy.axiom.core.entities.McpServerEntity;
import io.apitomy.axiom.core.entities.SecretEntity;
import io.apitomy.axiom.core.entities.ToolDefinitionEntity;
import io.apitomy.axiom.core.entities.ToolsetEntity;
import io.apitomy.axiom.core.entities.WorkflowDefinitionEntity;
import io.apitomy.axiom.core.services.SecretExpiry;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ManagedContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Builds {@link ValidationContext} instances from the database, optionally extended with names of items
 * pending in a configuration pack or an assistant session directory.
 */
@ApplicationScoped
public class ValidationContextFactory {

    private static final Logger LOG = Logger.getLogger(ValidationContextFactory.class);

    @Inject
    ObjectMapper objectMapper;

    @ConfigProperty(name = "axiom.secrets.expiry-warning-days", defaultValue = "7")
    int defaultWarnDays;

    /**
     * Reads the names of all existing referenceable entities from the database.
     *
     * @return a context containing database names only
     */
    @Transactional(Transactional.TxType.SUPPORTS)
    public ValidationContext databaseOnly() {
        ManagedContext requestContext = Arc.container() != null ? Arc.container().requestContext() : null;
        boolean activated = requestContext != null && !requestContext.isActive();
        if (activated) {
            requestContext.activate();
        }
        try {
            List<WorkflowDefinitionEntity> workflows = WorkflowDefinitionEntity.listAll();
            List<ActionTypeEntity> actionTypes = ActionTypeEntity.listAll();
            List<SecretEntity> secrets = SecretEntity.listAll();
            Instant now = Instant.now();
            Map<String, SecretExpiry.Status> secretStatuses = secrets.stream().collect(Collectors.toMap(
                    s -> s.name,
                    s -> SecretExpiry.status(s.expiresOn, s.warnDaysBefore, defaultWarnDays, now)));
            return new ValidationContext(
                    collect(ToolDefinitionEntity.<ToolDefinitionEntity>listAll(), t -> t.name),
                    collect(ToolsetEntity.<ToolsetEntity>listAll(), t -> t.name),
                    collect(actionTypes, a -> a.name),
                    collect(workflows, w -> w.name),
                    workflows.stream().map(w -> w.id).collect(Collectors.toCollection(HashSet::new)),
                    collect(EventSourceEntity.<EventSourceEntity>listAll(), e -> e.id),
                    collect(secrets, s -> s.name),
                    actionTypeInputs(actionTypes),
                    actionTypeOutputs(actionTypes),
                    collect(McpServerEntity.<McpServerEntity>listAll(), m -> m.name),
                    secretStatuses);
        } finally {
            if (activated) {
                requestContext.deactivate();
            }
        }
    }

    /**
     * Database names unioned with the names of items contained in a configuration pack.
     *
     * @param pack the configuration pack JSON
     * @return the combined context
     */
    public ValidationContext forPack(JsonNode pack) {
        ValidationContext db = databaseOnly();
        return new ValidationContext(
                union(db.toolNames(), packNames(pack, "tools", "name")),
                union(db.toolsetNames(), packNames(pack, "toolsets", "name")),
                union(db.actionTypeNames(), packNames(pack, "actionTypes", "name")),
                union(db.workflowDefinitionNames(), packNames(pack, "workflowDefinitions", "name")),
                db.workflowDefinitionIds(),
                union(db.eventSourceIds(), packNames(pack, "eventSources", "id")),
                db.secretNames(),
                overlay(db.actionTypeInputs(), pendingInputs(pack != null ? pack.path("actionTypes") : null)),
                overlayOutputs(db.actionTypeOutputs(),
                        pendingOutputs(pack != null ? pack.path("actionTypes") : null)),
                union(db.mcpServerNames(), packNames(pack, "mcpServers", "name")),
                db.secretStatuses());
    }

    /**
     * A context in which the given draft items count as existing, in addition to the database. Used by the
     * workbench, whose drafts live in the database rather than in a pack or a directory.
     *
     * @param items draft items in configuration-pack form, by type
     * @return the context
     */
    public ValidationContext forItems(Map<ConfigItemType, List<JsonNode>> items) {
        ValidationContext db = databaseOnly();
        List<JsonNode> actionTypes = items.getOrDefault(ConfigItemType.ACTION_TYPE, List.of());
        return new ValidationContext(
                union(db.toolNames(), itemNames(items, ConfigItemType.TOOL)),
                db.toolsetNames(),
                union(db.actionTypeNames(), itemNames(items, ConfigItemType.ACTION_TYPE)),
                union(db.workflowDefinitionNames(), itemNames(items, ConfigItemType.WORKFLOW)),
                db.workflowDefinitionIds(),
                db.eventSourceIds(),
                db.secretNames(),
                overlay(db.actionTypeInputs(), pendingInputs(actionTypes)),
                overlayOutputs(db.actionTypeOutputs(), pendingOutputs(actionTypes)),
                db.mcpServerNames(),
                db.secretStatuses());
    }

    private static Set<String> itemNames(Map<ConfigItemType, List<JsonNode>> items, ConfigItemType type) {
        Set<String> names = new HashSet<>();
        for (JsonNode item : items.getOrDefault(type, List.of())) {
            String name = item.path("name").asString("");
            if (!name.isBlank()) {
                names.add(name);
            }
        }
        return names;
    }

    /**
     * Database names unioned with the names of items written to an assistant session directory.
     *
     * @param workDir the session working directory
     * @return the combined context
     */
    public ValidationContext forDirectory(Path workDir) {
        ValidationContext db = databaseOnly();
        List<DirectoryFile> actionTypes = directoryFiles(workDir, ConfigItemType.ACTION_TYPE);
        return new ValidationContext(
                union(db.toolNames(), names(directoryFiles(workDir, ConfigItemType.TOOL), "name")),
                union(db.toolsetNames(), names(directoryFiles(workDir, ConfigItemType.TOOLSET), "name")),
                union(db.actionTypeNames(), names(actionTypes, "name")),
                union(db.workflowDefinitionNames(), names(directoryFiles(workDir, ConfigItemType.WORKFLOW), "name")),
                db.workflowDefinitionIds(),
                union(db.eventSourceIds(), names(directoryFiles(workDir, ConfigItemType.EVENT_SOURCE), "id")),
                db.secretNames(),
                overlay(db.actionTypeInputs(), pendingInputs(actionTypes.stream()
                        .map(DirectoryFile::content).filter(c -> c != null).toList())),
                overlayOutputs(db.actionTypeOutputs(), pendingOutputs(actionTypes.stream()
                        .map(DirectoryFile::content).filter(c -> c != null).toList())),
                db.mcpServerNames(),
                db.secretStatuses());
    }

    /**
     * Builds declared-input maps (input name to required) for the given action types.
     *
     * @param actionTypes the action type entities
     * @return action type name to (input name to required)
     */
    public static Map<String, Map<String, Boolean>> actionTypeInputs(List<ActionTypeEntity> actionTypes) {
        Map<String, Map<String, Boolean>> result = new HashMap<>();
        for (ActionTypeEntity at : actionTypes) {
            Map<String, Boolean> inputs = new LinkedHashMap<>();
            if (at.inputs != null) {
                at.inputs.forEach(f -> inputs.put(f.name, f.required));
            }
            result.put(at.name, inputs);
        }
        return result;
    }


    /**
     * Builds declared output names for the given action types.
     *
     * @param actionTypes the action type entities
     * @return action type name to output names
     */
    public static Map<String, Set<String>> actionTypeOutputs(List<ActionTypeEntity> actionTypes) {
        Map<String, Set<String>> result = new HashMap<>();
        for (ActionTypeEntity at : actionTypes) {
            Set<String> outputs = new HashSet<>();
            if (at.outputs != null) {
                at.outputs.forEach(f -> outputs.add(f.name));
            }
            result.put(at.name, outputs);
        }
        return result;
    }

    private static Map<String, Set<String>> pendingOutputs(Iterable<JsonNode> actionTypes) {
        Map<String, Set<String>> result = new HashMap<>();
        if (actionTypes == null) {
            return result;
        }
        for (JsonNode item : actionTypes) {
            String name = item.path("name").asString("");
            if (name.isBlank()) {
                continue;
            }
            Set<String> outputs = new HashSet<>();
            item.path("outputs").forEach(o -> {
                String n = o.path("name").asString("");
                if (!n.isBlank()) {
                    outputs.add(n);
                }
            });
            result.put(name, outputs);
        }
        return result;
    }

    private static Map<String, Set<String>> overlayOutputs(Map<String, Set<String>> base,
                                                          Map<String, Set<String>> pending) {
        Map<String, Set<String>> result = new HashMap<>(base != null ? base : Map.of());
        result.putAll(pending);
        return result;
    }

    private static Map<String, Map<String, Boolean>> overlay(Map<String, Map<String, Boolean>> base,
                                                             Map<String, Map<String, Boolean>> pending) {
        Map<String, Map<String, Boolean>> result = new HashMap<>(base);
        result.putAll(pending);
        return result;
    }

    private static Map<String, Map<String, Boolean>> pendingInputs(Iterable<JsonNode> actionTypes) {
        Map<String, Map<String, Boolean>> result = new HashMap<>();
        if (actionTypes == null) {
            return result;
        }
        for (JsonNode item : actionTypes) {
            String name = item.path("name").asString("");
            if (name.isBlank()) {
                continue;
            }
            Map<String, Boolean> inputs = new LinkedHashMap<>();
            for (JsonNode input : item.path("inputs")) {
                String inputName = input.path("name").asString("");
                if (!inputName.isBlank()) {
                    inputs.put(inputName, input.path("required").asBoolean(false));
                }
            }
            result.put(name, inputs);
        }
        return result;
    }

    /**
     * One JSON file in an assistant session directory.
     *
     * @param basename the file name without {@code .json}
     * @param content  the parsed JSON, or null when the file cannot be read or parsed
     */
    private record DirectoryFile(String basename, JsonNode content) {
    }

    private List<DirectoryFile> directoryFiles(Path workDir, ConfigItemType type) {
        List<DirectoryFile> files = new ArrayList<>();
        if (workDir == null) {
            return files;
        }
        Path dir = workDir.resolve(type.directory());
        if (!Files.isDirectory(dir)) {
            return files;
        }
        try (Stream<Path> paths = Files.list(dir)) {
            paths.filter(f -> f.getFileName().toString().endsWith(".json")).sorted().forEach(f -> {
                String basename = f.getFileName().toString().replaceFirst("\\.json$", "");
                JsonNode content = null;
                try {
                    content = objectMapper.readTree(f.toFile());
                } catch (JacksonException e) {
                    LOG.debugf("Skipping unreadable %s: %s", f, e.getMessage());
                }
                files.add(new DirectoryFile(basename, content));
            });
        } catch (java.io.IOException e) {
            LOG.warnf("Failed to list %s: %s", dir, e.getMessage());
        }
        return files;
    }

    /**
     * Names of directory files: the JSON field value when present and non-blank, otherwise the basename.
     *
     * @param files     the files
     * @param nameField the JSON field holding the name
     * @return the names
     */
    private static Set<String> names(List<DirectoryFile> files, String nameField) {
        Set<String> names = new HashSet<>();
        for (DirectoryFile file : files) {
            String name = file.content() != null ? file.content().path(nameField).asString("") : "";
            names.add(name.isBlank() ? file.basename() : name);
        }
        return names;
    }

    private static <E> Set<String> collect(List<E> entities, Function<E, String> name) {
        return entities.stream().map(name).collect(Collectors.toCollection(HashSet::new));
    }

    private static Set<String> union(Set<String> a, Set<String> b) {
        Set<String> result = new HashSet<>(a);
        result.addAll(b);
        return result;
    }

    private static Set<String> packNames(JsonNode pack, String arrayField, String nameField) {
        Set<String> names = new HashSet<>();
        if (pack == null) {
            return names;
        }
        for (JsonNode item : pack.path(arrayField)) {
            String name = item.path(nameField).asString("");
            if (!name.isBlank()) {
                names.add(name);
            }
        }
        return names;
    }
}
