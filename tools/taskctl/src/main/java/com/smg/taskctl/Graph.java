package com.smg.taskctl;

import java.io.IOException;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/** The task graph as the raw YAML maps, so unknown keys and key order survive a save. */
public final class Graph {
    /** Critical-path result: total remaining points, topological order, float per open task. */
    public record Plan(int total, List<String> order, Map<String, Integer> slack) {
        List<String> critical() {
            return order.stream().filter(id -> Integer.valueOf(0).equals(slack.get(id))).toList();
        }
    }

    private final Map<String, Object> doc;

    private Graph(Map<String, Object> doc) {
        this.doc = doc;
    }

    public static Graph load(Path file) throws IOException {
        Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
        return new Graph(yaml.load(Files.readString(file)));
    }

    public void save(Path file) throws IOException {
        DumperOptions o = new DumperOptions();
        o.setIndent(4);
        o.setIndicatorIndent(2);
        o.setWidth(Integer.MAX_VALUE);
        Path tmp = Files.createTempFile(file.toAbsolutePath().getParent(), ".graph", ".tmp");
        try {
            try (Writer w = Files.newBufferedWriter(tmp)) {
                new Yaml(o).dump(doc, w);
            }
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> list(String key) {
        return (List<Map<String, Object>>) doc.get(key);
    }

    public List<Map<String, Object>> tasks() {
        return list("tasks");
    }

    public Map<String, Object> task(String id) {
        return tasks().stream().filter(t -> t.get("id").equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("unknown task " + id));
    }

    public static Status status(Map<String, Object> task) {
        return Status.valueOf((String) task.get("status"));
    }

    @SuppressWarnings("unchecked")
    static List<String> deps(Map<String, Object> task) {
        return (List<String>) task.get("depends_on");
    }

    private static Set<String> ids(List<Map<String, Object>> nodes) {
        return nodes.stream().map(n -> (String) n.get("id")).collect(Collectors.toSet());
    }

    public List<String> validate() {
        List<String> errors = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Stream.of("phases", "gates", "tasks").flatMap(k -> list(k).stream()).forEach(n -> {
            if (!seen.add((String) n.get("id"))) {
                errors.add("duplicate id " + n.get("id"));
            }
        });
        for (Map<String, Object> g : list("gates")) {
            if (!Set.of("OPEN", "RESOLVED").contains(g.get("status"))) {
                errors.add(g.get("id") + ": invalid gate status " + g.get("status"));
            }
        }
        Set<String> phases = ids(list("phases"));
        Set<String> deps = ids(list("gates"));
        deps.addAll(ids(tasks()));
        for (Map<String, Object> t : tasks()) {
            String id = (String) t.get("id");
            if (!phases.contains(t.get("parent"))) {
                errors.add(id + ": unknown parent " + t.get("parent"));
            }
            for (String d : deps(t)) {
                if (!deps.contains(d)) {
                    errors.add(id + ": unknown dependency " + d);
                }
            }
            try {
                status(t);
            } catch (RuntimeException e) {
                errors.add(id + ": invalid status " + t.get("status"));
            }
            if (!(t.get("effort") instanceof Integer e) || e < 0) {
                errors.add(id + ": effort must be an integer >= 0");
            }
        }
        cycle(errors);
        return errors;
    }

    public void requireValid() {
        List<String> errors = validate();
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(String.join("\n", errors));
        }
    }

    private void cycle(List<String> errors) {
        Map<String, Map<String, Object>> byId = new HashMap<>();
        tasks().forEach(t -> byId.put((String) t.get("id"), t));
        Set<String> done = new HashSet<>();
        for (String id : byId.keySet().stream().sorted().toList()) {
            walk(id, new ArrayList<>(), byId, done, errors);
        }
    }

    private void walk(String id, List<String> path, Map<String, Map<String, Object>> byId, Set<String> done,
            List<String> errors) {
        if (path.contains(id)) {
            List<String> loop = new ArrayList<>(path.subList(path.indexOf(id), path.size()));
            loop.add(id);
            errors.add("cycle: " + String.join(" -> ", loop));
        } else if (byId.containsKey(id) && done.add(id)) {
            path.add(id);
            deps(byId.get(id)).forEach(d -> walk(d, path, byId, done, errors));
            path.remove(path.size() - 1);
        }
    }

    private static int remaining(Map<String, Object> t) {
        return status(t).finished() ? 0 : (Integer) t.get("effort");
    }

    /** CPM over remaining effort; the graph must already be valid (acyclic). Gates are not nodes. */
    public Plan plan() {
        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
        tasks().forEach(t -> byId.put((String) t.get("id"), t));
        Map<String, Integer> start = new LinkedHashMap<>(); // insertion order is topological
        byId.keySet().forEach(id -> early(id, byId, start));
        int total = start.keySet().stream().mapToInt(id -> start.get(id) + remaining(byId.get(id))).max().orElse(0);
        List<String> order = new ArrayList<>(start.keySet());
        Map<String, Integer> finish = new HashMap<>(); // latest finish, tightened by successors
        order.forEach(id -> finish.put(id, total));
        Map<String, Integer> slack = new LinkedHashMap<>();
        for (int i = order.size() - 1; i >= 0; i--) {
            String id = order.get(i);
            Map<String, Object> t = byId.get(id);
            int late = finish.get(id) - remaining(t);
            for (String d : deps(t)) {
                if (byId.containsKey(d)) {
                    finish.put(d, Math.min(finish.get(d), late));
                }
            }
            if (!status(t).finished()) {
                slack.put(id, late - start.get(id));
            }
        }
        return new Plan(total, order, slack);
    }

    private void early(String id, Map<String, Map<String, Object>> byId, Map<String, Integer> start) {
        if (start.containsKey(id)) {
            return;
        }
        int s = 0;
        for (String d : deps(byId.get(id))) {
            if (byId.containsKey(d)) {
                early(d, byId, start);
                s = Math.max(s, start.get(d) + remaining(byId.get(d)));
            }
        }
        start.put(id, s);
    }

    /** Dependency is satisfied when the task is DONE or the gate is RESOLVED. */
    public boolean satisfied(String dep) {
        return tasks().stream().filter(t -> t.get("id").equals(dep)).findAny()
                .map(t -> status(t) == Status.DONE)
                .orElseGet(() -> list("gates").stream()
                        .anyMatch(g -> g.get("id").equals(dep) && "RESOLVED".equals(g.get("status"))));
    }
}
