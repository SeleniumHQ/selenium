// Licensed to the Software Freedom Conservancy (SFC) under one
// or more contributor license agreements.  See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership.  The SFC licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License.  You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.

package org.openqa.selenium.bidi;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.openqa.selenium.json.Json;

/**
 * Generates Java BiDi module classes and their supporting POJOs from the flat binding-neutral
 * {@code bidi_schema.json} produced by {@code project_bidi_schema.mjs}.
 *
 * <p>Usage: {@code BiDiGenerator <schema.json> <output.srcjar>}
 */
public class BiDiGenerator {

  private static final String BASE_PKG = "org.openqa.selenium.bidi";

  // Java reserved words that cannot appear as method names; append "_" to escape.
  private static final Set<String> JAVA_RESERVED =
      new java.util.HashSet<>(
          java.util.Arrays.asList(
              "abstract",
              "assert",
              "boolean",
              "break",
              "byte",
              "case",
              "catch",
              "char",
              "class",
              "const",
              "continue",
              "default",
              "do",
              "double",
              "else",
              "enum",
              "extends",
              "final",
              "finally",
              "float",
              "for",
              "goto",
              "if",
              "implements",
              "import",
              "instanceof",
              "int",
              "interface",
              "long",
              "native",
              "new",
              "package",
              "private",
              "protected",
              "public",
              "return",
              "short",
              "static",
              "strictfp",
              "super",
              "switch",
              "synchronized",
              "this",
              "throw",
              "throws",
              "transient",
              "try",
              "void",
              "volatile",
              "while"));

  private static final String API_JAVADOC =
      "/**\n"
          + " * This is an unsupported API. No compatibility guarantees are provided.\n"
          + " * It tracks the W3C WebDriver BiDi specification directly. As the specification\n"
          + " * evolves, this API will change or be removed without prior notice.\n"
          + " */\n";

  private static final String LICENSE =
      "// Licensed to the Software Freedom Conservancy (SFC) under one\n"
          + "// or more contributor license agreements.  See the NOTICE file\n"
          + "// distributed with this work for additional information\n"
          + "// regarding copyright ownership.  The SFC licenses this file\n"
          + "// to you under the Apache License, Version 2.0 (the\n"
          + "// \"License\"); you may not use this file except in compliance\n"
          + "// with the License.  You may obtain a copy of the License at\n"
          + "//\n"
          + "//   http://www.apache.org/licenses/LICENSE-2.0\n"
          + "//\n"
          + "// Unless required by applicable law or agreed to in writing,\n"
          + "// software distributed under the License is distributed on an\n"
          + "// \"AS IS\" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY\n"
          + "// KIND, either express or implied.  See the License for the\n"
          + "// specific language governing permissions and limitations\n"
          + "// under the License.\n\n"
          + "// This file is generated. Do not edit — regenerate via BiDiGenerator.\n\n";

  public static void main(String[] args) throws IOException {
    // The error classes are their own srcjar because Connection, which throws them, sits below
    // the generated modules in the build graph.
    boolean errorsOnly = args.length == 3 && "--errors".equals(args[0]);
    if (args.length != 2 && !errorsOnly) {
      System.err.println("Usage: BiDiGenerator [--errors] <schema.json> <output.srcjar>");
      System.exit(1);
    }

    Path schemaFile = Paths.get(args[args.length - 2]);
    Path outputJar = Paths.get(args[args.length - 1]).toAbsolutePath();

    String schemaText = new String(Files.readAllBytes(schemaFile), UTF_8);
    @SuppressWarnings("unchecked")
    Map<String, Object> schema = (Map<String, Object>) new Json().toType(schemaText, Json.MAP_TYPE);

    Path tempDir = Files.createTempDirectory("bidi-generated");
    try {
      if (errorsOnly) {
        ErrorsGenerator.generate(schema, tempDir);
      } else {
        new Generator(schema).generateAll(tempDir);
      }
      packToJar(tempDir, outputJar);
    } finally {
      deleteRecursive(tempDir);
    }
  }

  // ═══════════════════════════════════════════════════════════════
  // Error types
  // ═══════════════════════════════════════════════════════════════

  static final class ErrorsGenerator {

    private static final String PACKAGE = "org.openqa.selenium.bidi.protocol.errors";

    // The classic exception for each code WebDriver classic defines, as ErrorCodec maps it.
    // ErrorCodec itself is out of reach: it lives above the BiDi connection in the build graph.
    // "unable to capture screen" is left out because its ScreenshotException is too, and
    // "unknown error" because a BiDi error with no more specific code stays a BiDiException.
    private static final Map<String, String> CLASSIC =
        Map.ofEntries(
            Map.entry("detached shadow root", "org.openqa.selenium.DetachedShadowRootException"),
            Map.entry(
                "element click intercepted",
                "org.openqa.selenium.ElementClickInterceptedException"),
            Map.entry(
                "element not interactable", "org.openqa.selenium.ElementNotInteractableException"),
            Map.entry("insecure certificate", "org.openqa.selenium.InsecureCertificateException"),
            Map.entry("invalid argument", "org.openqa.selenium.InvalidArgumentException"),
            Map.entry("invalid cookie domain", "org.openqa.selenium.InvalidCookieDomainException"),
            Map.entry("invalid element state", "org.openqa.selenium.InvalidElementStateException"),
            Map.entry("invalid selector", "org.openqa.selenium.InvalidSelectorException"),
            Map.entry("invalid session id", "org.openqa.selenium.NoSuchSessionException"),
            Map.entry("javascript error", "org.openqa.selenium.JavascriptException"),
            Map.entry(
                "move target out of bounds",
                "org.openqa.selenium.interactions.MoveTargetOutOfBoundsException"),
            Map.entry("no such alert", "org.openqa.selenium.NoAlertPresentException"),
            Map.entry("no such cookie", "org.openqa.selenium.NoSuchCookieException"),
            Map.entry("no such element", "org.openqa.selenium.NoSuchElementException"),
            Map.entry("no such frame", "org.openqa.selenium.NoSuchFrameException"),
            Map.entry("no such shadow root", "org.openqa.selenium.NoSuchShadowRootException"),
            Map.entry("no such window", "org.openqa.selenium.NoSuchWindowException"),
            Map.entry("script timeout", "org.openqa.selenium.ScriptTimeoutException"),
            Map.entry("session not created", "org.openqa.selenium.SessionNotCreatedException"),
            Map.entry(
                "stale element reference", "org.openqa.selenium.StaleElementReferenceException"),
            Map.entry("timeout", "org.openqa.selenium.TimeoutException"),
            Map.entry("unable to set cookie", "org.openqa.selenium.UnableToSetCookieException"),
            Map.entry("unexpected alert open", "org.openqa.selenium.UnhandledAlertException"),
            Map.entry("unknown command", "org.openqa.selenium.UnsupportedCommandException"),
            Map.entry("unknown method", "org.openqa.selenium.UnsupportedCommandException"),
            Map.entry("unsupported operation", "org.openqa.selenium.UnsupportedCommandException"));

    private static final String UNKNOWN_ERROR = "unknown error";

    private ErrorsGenerator() {}

    static void generate(Map<String, Object> schema, Path outDir) throws IOException {
      List<String> codes = errorCodes(schema);
      String dir = PACKAGE.replace('.', '/') + "/";
      Map<String, String> typeByCode = new LinkedHashMap<>();
      for (String code : codes) {
        if (code.equals(UNKNOWN_ERROR)) {
          continue;
        }
        String classic = CLASSIC.get(code);
        if (classic != null) {
          typeByCode.put(code, classic);
        } else {
          String cls = exceptionName(code);
          typeByCode.put(code, cls);
          writeFile(outDir, dir + cls + ".java", exceptionClass(code, cls));
        }
      }
      writeFile(outDir, dir + "BiDiErrors.java", lookupClass(codes, typeByCode));
    }

    @SuppressWarnings("unchecked")
    private static List<String> errorCodes(Map<String, Object> schema) {
      Map<String, Object> types = (Map<String, Object>) schema.get("types");
      Map<String, Object> errorCode =
          types == null ? null : (Map<String, Object>) types.get("ErrorCode");
      if (errorCode == null || !(errorCode.get("values") instanceof List)) {
        throw new IllegalStateException(
            "schema has no ErrorCode enum to generate error types from");
      }
      return (List<String>) errorCode.get("values");
    }

    // "no such intercept" -> NoSuchInterceptException
    static String exceptionName(String code) {
      StringBuilder name = new StringBuilder();
      for (String word : code.split("[^A-Za-z0-9]+")) {
        if (!word.isEmpty()) {
          name.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
        }
      }
      return name.append("Exception").toString();
    }

    private static String exceptionClass(String code, String cls) {
      return LICENSE
          + "package "
          + PACKAGE
          + ";\n\n"
          + "import org.jetbrains.annotations.ApiStatus;\n"
          + "import org.openqa.selenium.Beta;\n"
          + "import org.openqa.selenium.WebDriverException;\n\n"
          + API_JAVADOC.replace(
              "/**\n * ", "/**\n * Thrown for the BiDi {@code \"" + code + "\"} error.\n *\n * <p>")
          + "@Beta\n"
          + "@ApiStatus.Internal\n"
          + "public class "
          + cls
          + " extends WebDriverException {\n\n"
          + "  public "
          + cls
          + "(String message) {\n"
          + "    super(message);\n"
          + "  }\n"
          + "}\n";
    }

    private static String lookupClass(List<String> codes, Map<String, String> typeByCode) {
      StringBuilder sb = new StringBuilder(LICENSE);
      sb.append("package ").append(PACKAGE).append(";\n\n");
      sb.append("import java.util.Set;\n");
      sb.append("import org.jetbrains.annotations.ApiStatus;\n");
      sb.append("import org.jspecify.annotations.Nullable;\n");
      sb.append("import org.openqa.selenium.Beta;\n");
      sb.append("import org.openqa.selenium.WebDriverException;\n\n");
      sb.append(API_JAVADOC);
      sb.append("@Beta\n");
      sb.append("@ApiStatus.Internal\n");
      sb.append("public final class BiDiErrors {\n\n");
      sb.append("  private static final Set<String> CODES =\n      Set.of(");
      for (int i = 0; i < codes.size(); i++) {
        sb.append(i == 0 ? "" : ", ").append(literal(codes.get(i)));
      }
      sb.append(");\n\n");
      sb.append("  private BiDiErrors() {}\n\n");
      sb.append("  /** Every error code the BiDi specification defines. */\n");
      sb.append("  public static Set<String> codes() {\n    return CODES;\n  }\n\n");
      sb.append("  /**\n");
      sb.append(
          "   * The exception for a BiDi error code: the WebDriver classic exception for a code\n");
      sb.append("   * the two protocols share, a dedicated exception for any other code the\n");
      sb.append(
          "   * specification defines, and {@code null} for \"unknown error\" or a code outside\n");
      sb.append("   * the specification.\n");
      sb.append("   */\n");
      sb.append(
          "  public static @Nullable WebDriverException fromCode(String code, String message) {\n");
      sb.append("    switch (code) {\n");
      for (Map.Entry<String, String> e : typeByCode.entrySet()) {
        sb.append("      case ")
            .append(literal(e.getKey()))
            .append(":\n        return new ")
            .append(e.getValue())
            .append("(message);\n");
      }
      sb.append("      default:\n        return null;\n");
      sb.append("    }\n  }\n}\n");
      return sb.toString();
    }

    private static String literal(String value) {
      return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
  }

  // ═══════════════════════════════════════════════════════════════
  // Generator
  // ═══════════════════════════════════════════════════════════════

  private static class Generator {

    private final Map<String, Object> schema;
    private final Map<String, Map<String, Object>> types = new LinkedHashMap<>();

    /** Types reachable from command/event params and results — the only ones that get generated. */
    private final Set<String> reachable;

    /** Types reachable from command params — the only ones that need toMap(). */
    private final Set<String> senderTypes;

    /**
     * Types reachable from command results or event params — i.e. types a caller can receive. A
     * type in both this set and {@code senderTypes} is used bidirectionally (e.g.
     * script.SharedReference: built to send as a script argument, and also received inside a remote
     * value) and is the only case that needs an immutable value class plus a separate Builder — see
     * {@link #appendBuilder}.
     */
    private final Set<String> receivableTypes;

    /**
     * Maps a variant record/union name to every parent union it belongs to. A type can genuinely
     * belong to more than one union at once (e.g. PrimitiveProtocolValue is a member of both
     * RemoteValue and LocalValue) — unions are generated as interfaces specifically so this is a
     * real "implements/extends more than one" relationship, not something that has to be dropped.
     */
    private final Map<String, List<String>> variantParent;

    /**
     * Maps a scalar-union alias's object (ref) arm to the alias(es) it implements — the same idea
     * as {@link #variantParent}, but for a scalar-union alias's ref arm (e.g. input.ElementOrigin
     * implementing input.Origin) rather than a named union's variants. See {@link
     * #isScalarUnionAlias}.
     */
    private final Map<String, List<String>> scalarUnionParent;

    /**
     * Synthetic types (anonymous CDDL constructs hoisted by the normalizer) keyed by their owner
     * type name. They are emitted as nested static classes instead of top-level files.
     */
    private final Map<String, List<String>> syntheticChildren;

    @SuppressWarnings("unchecked")
    Generator(Map<String, Object> schema) {
      schema = foldVendorExtensions(schema);
      this.schema =
          (Map<String, Object>)
              inlineSyntheticMaps(schema, (Map<String, Object>) schema.get("types"));
      Map<String, Object> rawTypes = (Map<String, Object>) this.schema.get("types");
      if (rawTypes != null) {
        for (Map.Entry<String, Object> entry : rawTypes.entrySet()) {
          types.put(entry.getKey(), (Map<String, Object>) entry.getValue());
        }
      }
      List<Map<String, Object>> commands = allCommands();
      List<Map<String, Object>> events =
          Optional.ofNullable((List<Map<String, Object>>) schema.get("events"))
              .orElse(Collections.emptyList());
      this.reachable = computeReachable(commands, events);
      this.senderTypes = computeSenderTypes();
      this.receivableTypes = computeReceivableTypes();
      this.variantParent = computeVariantParent();
      this.scalarUnionParent = computeScalarUnionParent();
      this.syntheticChildren = computeSyntheticChildren();
    }

    // The spec's commands plus the vendor-variant commands foldVendorExtensions adds (each sends a
    // vendor-variant params record), so those records count as reachable, sendable types.
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> allCommands() {
      List<Map<String, Object>> all = new ArrayList<>();
      for (String key : new String[] {"commands", "vendorCommands"}) {
        Object list = schema.get(key);
        if (list instanceof List) all.addAll((List<Map<String, Object>>) list);
      }
      return all;
    }

    @SuppressWarnings("unchecked")
    private Map<String, List<String>> computeSyntheticChildren() {
      Map<String, List<String>> result = new LinkedHashMap<>();
      for (Map.Entry<String, Map<String, Object>> e : types.entrySet()) {
        Map<String, Object> node = e.getValue();
        if (!Boolean.TRUE.equals(node.get("synthetic"))) continue;
        // A synthetic map record is inlined as java.util.Map<String, V> on its field (see
        // syntheticMapValue), so it must not also be emitted as an empty nested class.
        if (syntheticMapValue(node) != null) continue;
        String owner = str(node, "owner");
        if (owner != null) {
          result.computeIfAbsent(owner, k -> new ArrayList<>()).add(e.getKey());
        }
      }
      return result;
    }

    @SuppressWarnings("unchecked")
    private Set<String> computeSenderTypes() {
      List<Map<String, Object>> commands = allCommands();
      Set<String> result = new LinkedHashSet<>();
      java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
      for (Map<String, Object> cmd : commands) {
        seedRef(mapField(cmd, "params"), queue, result);
      }
      while (!queue.isEmpty()) {
        String name = queue.poll();
        Map<String, Object> node = types.get(name);
        if (node == null) continue;
        collectRefs(node, queue, result);
        if (Boolean.TRUE.equals(node.get("synthetic"))) {
          String owner = str(node, "owner");
          if (owner != null && result.add(owner)) queue.add(owner);
        }
        // Union variants that extend a senderType union must also implement toMap().
        // Include them so appendRecordBody generates the override.
        if ("union".equals(str(node, "kind"))) {
          List<String> variants = (List<String>) node.get("variants");
          if (variants != null) {
            for (String v : variants) {
              if (result.add(v)) queue.add(v);
            }
          }
          Map<String, Object> sel = mapField(node, "selector");
          if (sel != null) {
            List<Map<String, Object>> svs = (List<Map<String, Object>>) sel.get("variants");
            if (svs != null) {
              for (Map<String, Object> sv : svs) {
                String ref = str(sv, "ref");
                if (ref != null && result.add(ref)) queue.add(ref);
              }
            }
            String def = str(sel, "default");
            if (def != null && result.add(def)) queue.add(def);
          }
        }
      }
      return result;
    }

    @SuppressWarnings("unchecked")
    private Set<String> computeReceivableTypes() {
      List<Map<String, Object>> commands = allCommands();
      List<Map<String, Object>> events =
          Optional.ofNullable((List<Map<String, Object>>) schema.get("events"))
              .orElse(Collections.emptyList());
      Set<String> result = new LinkedHashSet<>();
      java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
      for (Map<String, Object> cmd : commands) {
        seedRef(mapField(cmd, "result"), queue, result);
      }
      for (Map<String, Object> evt : events) {
        seedRef(mapField(evt, "params"), queue, result);
      }
      while (!queue.isEmpty()) {
        String name = queue.poll();
        Map<String, Object> node = types.get(name);
        if (node == null) continue;
        collectRefs(node, queue, result);
        if (Boolean.TRUE.equals(node.get("synthetic"))) {
          String owner = str(node, "owner");
          if (owner != null && result.add(owner)) queue.add(owner);
        }
        if ("union".equals(str(node, "kind"))) {
          List<String> variants = (List<String>) node.get("variants");
          if (variants != null) {
            for (String v : variants) {
              if (result.add(v)) queue.add(v);
            }
          }
          Map<String, Object> sel = mapField(node, "selector");
          if (sel != null) {
            List<Map<String, Object>> svs = (List<Map<String, Object>>) sel.get("variants");
            if (svs != null) {
              for (Map<String, Object> sv : svs) {
                String ref = str(sv, "ref");
                if (ref != null && result.add(ref)) queue.add(ref);
              }
            }
            String def = str(sel, "default");
            if (def != null && result.add(def)) queue.add(def);
          }
        }
      }
      return result;
    }

    @SuppressWarnings("unchecked")
    private Map<String, List<String>> computeVariantParent() {
      Map<String, List<String>> result = new LinkedHashMap<>();
      for (Map.Entry<String, Map<String, Object>> e : types.entrySet()) {
        String unionName = e.getKey();
        Map<String, Object> node = e.getValue();
        if (!"union".equals(str(node, "kind"))) continue;
        List<String> variants = (List<String>) node.get("variants");
        if (variants == null) continue;
        for (String variant : variants) {
          result.computeIfAbsent(variant, k -> new ArrayList<>()).add(unionName);
        }
      }
      return result;
    }

    @SuppressWarnings("unchecked")
    private Map<String, List<String>> computeScalarUnionParent() {
      Map<String, List<String>> result = new LinkedHashMap<>();
      for (Map.Entry<String, Map<String, Object>> e : types.entrySet()) {
        String aliasName = e.getKey();
        Map<String, Object> node = e.getValue();
        if (!isScalarUnionAlias(node)) continue;
        List<Map<String, Object>> unionArms =
            (List<Map<String, Object>>) mapField(node, "type").get("union");
        for (Map<String, Object> arm : unionArms) {
          String ref = str(arm, "ref");
          if (ref != null) {
            result.computeIfAbsent(ref, k -> new ArrayList<>()).add(aliasName);
          }
        }
      }
      return result;
    }

    /**
     * Reachable parent unions (and scalar-union aliases) for {@code typeName}, in declaration
     * order.
     */
    private List<String> reachableParents(String typeName) {
      List<String> parents =
          new ArrayList<>(variantParent.getOrDefault(typeName, Collections.emptyList()));
      parents.addAll(scalarUnionParent.getOrDefault(typeName, Collections.emptyList()));
      return parents.stream().filter(reachable::contains).collect(Collectors.toList());
    }

    @SuppressWarnings("unchecked")
    void generateAll(Path outDir) throws IOException {
      List<Map<String, Object>> commands =
          Optional.ofNullable((List<Map<String, Object>>) schema.get("commands"))
              .orElse(Collections.emptyList());
      List<Map<String, Object>> events =
          Optional.ofNullable((List<Map<String, Object>>) schema.get("events"))
              .orElse(Collections.emptyList());

      Map<String, List<Map<String, Object>>> cmdByDomain = groupByDomain(commands);
      Map<String, List<Map<String, Object>>> evtByDomain = groupByDomain(events);
      Map<String, List<Map<String, Object>>> vendorCmdByDomain =
          groupByDomain(
              Optional.ofNullable((List<Map<String, Object>>) schema.get("vendorCommands"))
                  .orElse(Collections.emptyList()));

      Set<String> domains = new LinkedHashSet<>();
      domains.addAll(cmdByDomain.keySet());
      domains.addAll(evtByDomain.keySet());

      for (String domain : domains) {
        generateModule(
            domain,
            cmdByDomain.getOrDefault(domain, Collections.emptyList()),
            evtByDomain.getOrDefault(domain, Collections.emptyList()),
            vendorCmdByDomain.getOrDefault(domain, Collections.emptyList()),
            outDir);
      }

      for (Map.Entry<String, Map<String, Object>> entry : types.entrySet()) {
        String name = entry.getKey();
        if (!reachable.contains(name)) continue;

        Map<String, Object> node = entry.getValue();
        // Synthetic types are emitted as nested static classes inside their owner's file.
        if (Boolean.TRUE.equals(node.get("synthetic"))) continue;

        String kind = str(node, "kind");

        if ("record".equals(kind)) {
          generateRecord(name, node, outDir);
        } else if ("enum".equals(kind)) {
          generateEnum(name, node, outDir);
        } else if ("union".equals(kind)) {
          Map<String, Object> selector = mapField(node, "selector");
          if (selector == null || !Boolean.TRUE.equals(selector.get("correlated"))) {
            generateUnion(name, node, outDir);
          }
          // correlated unions are protocol-internal; skip code generation
        } else if (isScalarUnionAlias(node)) {
          generateScalarUnionAlias(name, node, outDir);
        }
        // any other "alias" → resolved inline, no class generated
      }
    }

    /** BFS over the type graph seeded by direct params/result refs from commands and events. */
    @SuppressWarnings("unchecked")
    private Set<String> computeReachable(
        List<Map<String, Object>> commands, List<Map<String, Object>> events) {
      Set<String> reachable = new LinkedHashSet<>();
      java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();

      for (Map<String, Object> cmd : commands) {
        seedRef(mapField(cmd, "params"), queue, reachable);
        seedRef(mapField(cmd, "result"), queue, reachable);
      }
      for (Map<String, Object> evt : events) {
        seedRef(mapField(evt, "params"), queue, reachable);
      }

      while (!queue.isEmpty()) {
        String name = queue.poll();
        Map<String, Object> node = types.get(name);
        if (node == null) continue;
        collectRefs(node, queue, reachable);
        // Synthetic types are nested inside their owner — the owner must also be generated.
        if (Boolean.TRUE.equals(node.get("synthetic"))) {
          String owner = str(node, "owner");
          if (owner != null && reachable.add(owner)) queue.add(owner);
        }
        // Union variant strings are not covered by collectRefs (which only follows {ref:...} maps).
        // Add them explicitly so discriminated-dispatch targets are generated.
        if ("union".equals(str(node, "kind"))) {
          @SuppressWarnings("unchecked")
          List<String> variants = (List<String>) node.get("variants");
          if (variants != null) {
            for (String v : variants) {
              if (reachable.add(v)) queue.add(v);
            }
          }
          @SuppressWarnings("unchecked")
          Map<String, Object> sel = (Map<String, Object>) node.get("selector");
          if (sel != null) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> svs = (List<Map<String, Object>>) sel.get("variants");
            if (svs != null) {
              for (Map<String, Object> sv : svs) {
                String ref = str(sv, "ref");
                if (ref != null && reachable.add(ref)) queue.add(ref);
              }
            }
            String def = str(sel, "default");
            if (def != null && reachable.add(def)) queue.add(def);
          }
        }
      }
      return reachable;
    }

    // A command/event's params or result is not always a direct {"ref": ...} — it can be a
    // container wrapping one, e.g. {"list": {"ref": "test.Item"}} for a command whose result is
    // directly a list of records (see resolveCommandResultArg). Delegating to collectRefs, which
    // already recurses through arbitrarily nested Map/List structures looking for "ref" keys,
    // seeds those nested types too instead of only ever finding a ref at the very top level.
    private static void seedRef(
        Map<String, Object> typeRef, java.util.ArrayDeque<String> queue, Set<String> reachable) {
      if (typeRef == null) return;
      collectRefs(typeRef, queue, reachable);
    }

    @SuppressWarnings("unchecked")
    private static void collectRefs(
        Object node, java.util.ArrayDeque<String> queue, Set<String> reachable) {
      if (node instanceof Map) {
        Map<String, Object> m = (Map<String, Object>) node;
        String ref = str(m, "ref");
        if (ref != null && reachable.add(ref)) queue.add(ref);
        for (Object v : m.values()) collectRefs(v, queue, reachable);
      } else if (node instanceof List) {
        for (Object item : (List<?>) node) collectRefs(item, queue, reachable);
      }
    }

    // ─── Module class ─────────────────────────────────────────────

    private void generateModule(
        String domain,
        List<Map<String, Object>> commands,
        List<Map<String, Object>> events,
        List<Map<String, Object>> vendorCommands,
        Path outDir)
        throws IOException {

      // Module classes live in bidi.protocol.module (not bidi.protocol.{domain}), deliberately
      // kept separate from the hand-written bidi.module package so generated and hand-written
      // facades never collide on package or class name during the migration.
      String pkg = "org.openqa.selenium.bidi.protocol.module";
      // Use "" as context domain so all POJO type refs in the module class are fully
      // qualified (they live in bidi.{domain}, which never matches "").
      String moduleDomain = "";
      String cls = capitalize(domain);

      StringBuilder sb = new StringBuilder();
      sb.append(LICENSE);
      sb.append("package ").append(pkg).append(";\n\n");
      sb.append("import org.jetbrains.annotations.ApiStatus;\n");
      sb.append("import org.openqa.selenium.Beta;\n");
      sb.append("import org.openqa.selenium.WebDriver;\n");
      sb.append("import org.openqa.selenium.bidi.Command;\n");
      sb.append("import org.openqa.selenium.bidi.ConverterFunctions;\n");
      sb.append("import org.openqa.selenium.bidi.Event;\n");
      sb.append("import org.openqa.selenium.bidi.Module;\n");
      sb.append("\n");
      sb.append(API_JAVADOC);
      sb.append("@Beta\n");
      sb.append("@ApiStatus.Internal\n");
      sb.append("@SuppressWarnings(\"unchecked\")\n");
      sb.append("public class ").append(cls).append(" extends Module {\n\n");

      // Static Event constants
      for (Map<String, Object> evt : events) {
        String method = str(evt, "method");
        String evtName = str(evt, "name");
        Map<String, Object> paramsRef = mapField(evt, "params");
        String evtConstant = toConstantName(evtName);

        if (paramsRef != null) {
          String javaType = resolveJavaType(paramsRef, moduleDomain, true);
          String mapper = resolveEventMapper(paramsRef, moduleDomain);
          sb.append("  public static final Event<")
              .append(javaType)
              .append("> ")
              .append(evtConstant)
              .append(" =\n")
              .append("      new Event<>(\"")
              .append(method)
              .append("\", ")
              .append(mapper)
              .append(");\n\n");
        } else {
          sb.append("  public static final Event<Void> ")
              .append(evtConstant)
              .append(" =\n")
              .append("      new Event<>(\"")
              .append(method)
              .append("\", map -> null);\n\n");
        }
      }

      sb.append("  public ").append(cls).append("(WebDriver driver) {\n");
      sb.append("    super(driver);\n");
      sb.append("  }\n\n");

      appendCommandMethods(sb, commands, moduleDomain, "");

      // The vendor variant of this module (#18184): a subclass that sends a vendor-variant params
      // record, so a vendor-only field reaches the wire only when the caller picks the variant.
      // Choosing the variant for a session's browser belongs to the layer that owns the session.
      Map<String, List<Map<String, Object>>> byVendor = new LinkedHashMap<>();
      for (Map<String, Object> cmd : vendorCommands) {
        byVendor.computeIfAbsent(str(cmd, "vendor"), k -> new ArrayList<>()).add(cmd);
      }
      for (Map.Entry<String, List<Map<String, Object>>> v : byVendor.entrySet()) {
        String variant = capitalize(v.getKey());
        sb.append("  /** ")
            .append(v.getKey())
            .append(": vendor variant of ")
            .append(cls)
            .append(", for a session on that vendor's browser. */\n");
        sb.append("  @Beta\n");
        sb.append("  @ApiStatus.Internal\n");
        sb.append("  public static class ")
            .append(variant)
            .append(" extends ")
            .append(cls)
            .append(" {\n\n");
        sb.append("    public ").append(variant).append("(WebDriver driver) {\n");
        sb.append("      super(driver);\n");
        sb.append("    }\n\n");
        appendCommandMethods(sb, v.getValue(), moduleDomain, "  ");
        sb.append("  }\n\n");
      }

      sb.append("}\n");

      writeFile(outDir, pkg.replace('.', '/') + "/" + cls + ".java", sb.toString());
    }

    private void appendCommandMethods(
        StringBuilder sb, List<Map<String, Object>> commands, String moduleDomain, String indent) {
      for (Map<String, Object> cmd : commands) {
        String method = str(cmd, "method");
        String cmdName = escapeReserved(str(cmd, "name"));
        Map<String, Object> paramsRef = mapField(cmd, "params");
        Map<String, Object> resultRef = mapField(cmd, "result");

        String returnType;
        String resultArg;
        if (resultRef == null) {
          returnType = "void";
          resultArg = null;
        } else {
          returnType = resolveJavaType(resultRef, moduleDomain, true);
          resultArg = resolveCommandResultArg(resultRef, moduleDomain);
        }

        String paramsArgDecl = "";
        String paramsMapExpr = "java.util.Collections.emptyMap()";
        if (paramsRef != null) {
          String paramsType = resolveJavaType(paramsRef, moduleDomain, true);
          paramsArgDecl = paramsType + " params";
          paramsMapExpr = "params.toMap()";
        }

        sb.append(indent)
            .append("  public ")
            .append(returnType)
            .append(" ")
            .append(cmdName)
            .append("(")
            .append(paramsArgDecl)
            .append(") {\n");

        if ("void".equals(returnType)) {
          sb.append(indent)
              .append("    send(new Command<>(\"")
              .append(method)
              .append("\", ")
              .append(paramsMapExpr)
              .append("));\n");
        } else if (resultArg != null) {
          sb.append(indent)
              .append("    return send(new Command<>(\"")
              .append(method)
              .append("\", ")
              .append(paramsMapExpr)
              .append(", ")
              .append(resultArg)
              .append("));\n");
        } else {
          sb.append(indent)
              .append("    return send(new Command<>(\"")
              .append(method)
              .append("\", ")
              .append(paramsMapExpr)
              .append("));\n");
        }
        sb.append(indent).append("  }\n\n");
      }
    }

    // ─── Record POJO ──────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private void generateRecord(String typeName, Map<String, Object> node, Path outDir)
        throws IOException {

      String domain = domainOf(typeName);
      String pkg = domainPackage(domain);
      String cls = simpleNameOf(typeName);
      boolean isReceivable = receivableTypes.contains(typeName);
      boolean extensible = Boolean.TRUE.equals(node.get("extensible"));
      List<Map<String, Object>> rawFields =
          (List<Map<String, Object>>)
              Optional.ofNullable(node.get("fields")).orElse(Collections.emptyList());
      boolean hasReservedWordField =
          rawFields.stream().map(this::parseField).anyMatch(f -> !f.name.equals(f.wire));
      // A receivable, non-extensible type deserializes through ConstructorCoercer (no generated
      // fromJson of its own, unless a reserved-word field forces one — that bypasses
      // ConstructorCoercer entirely via StaticInitializerCoercer, so the annotation would be
      // inert there). Everywhere else, this opts the type into the "warn instead of silently
      // ignoring" half of undeclared-field handling — extensible types don't need it, since they
      // capture rather than drop.
      boolean warnsOnUnknownFields = isReceivable && !extensible && !hasReservedWordField;

      StringBuilder sb = new StringBuilder();
      sb.append(LICENSE);
      sb.append("package ").append(pkg).append(";\n\n");
      // Collections/LinkedHashMap/Set are imported unconditionally rather than gated on
      // needsToMap: a nested synthetic class in this same file may independently need them for
      // toMap() or an extensible type's extras map (see appendRecordBody), and computing that
      // file-wide isn't worth it against a harmless unused import.
      sb.append("import java.util.Collections;\n");
      sb.append("import java.util.LinkedHashMap;\n");
      // Always imported: needed by fromJson() (see appendFromJson) whenever this class, or any
      // nested synthetic class in this file, has an escaped-reserved-word field.
      sb.append("import java.util.Map;\n");
      sb.append("import java.util.Objects;\n");
      sb.append("import java.util.Optional;\n");
      sb.append("import java.util.Set;\n");
      sb.append("import org.jetbrains.annotations.ApiStatus;\n");
      sb.append("import org.jspecify.annotations.Nullable;\n");
      sb.append("import org.openqa.selenium.Beta;\n");
      // BiDiException is needed by nested enum fromJson() methods and union fromMap() methods.
      // ConverterFunctions.JSON is needed by fromJson() (see appendFromJson) — same condition as
      // the Json/TypeToken imports above.
      sb.append("import org.openqa.selenium.bidi.BiDiException;\n");
      sb.append("import org.openqa.selenium.bidi.ConverterFunctions;\n");
      sb.append("import org.openqa.selenium.json.Json;\n");
      sb.append("import org.openqa.selenium.json.TypeToken;\n");
      sb.append("import org.openqa.selenium.json.WarnOnUnknownFields;\n\n");
      sb.append(API_JAVADOC);
      sb.append("@Beta\n");
      sb.append("@ApiStatus.Internal\n");
      if (warnsOnUnknownFields) {
        sb.append("@WarnOnUnknownFields\n");
      }
      // Unions are generated as interfaces, so a type belonging to more than one union (e.g.
      // PrimitiveProtocolValue in both RemoteValue and LocalValue) genuinely implements all of
      // them — no single-inheritance conflict to work around.
      List<String> parentUnionRefs = reachableParents(typeName);
      String implementsClause =
          parentUnionRefs.isEmpty()
              ? ""
              : " implements "
                  + parentUnionRefs.stream()
                      .map(r -> resolveRefToJavaClass(r, domain))
                      .collect(Collectors.joining(", "));
      sb.append("public class ").append(cls).append(implementsClause).append(" {\n\n");

      appendRecordBody(sb, typeName, node, domain, "  ");
      appendNestedSynthetics(sb, typeName, domain, "  ");

      sb.append("}\n");
      writeFile(outDir, pkg.replace('.', '/') + "/" + cls + ".java", sb.toString());
    }

    @SuppressWarnings("unchecked")
    private void appendRecordBody(
        StringBuilder sb, String typeName, Map<String, Object> node, String domain, String m) {

      String cls =
          Boolean.TRUE.equals(node.get("synthetic")) ? str(node, "label") : simpleNameOf(typeName);
      List<Map<String, Object>> rawFields =
          (List<Map<String, Object>>)
              Optional.ofNullable(node.get("fields")).orElse(Collections.emptyList());
      List<FieldInfo> fields =
          rawFields.stream().map(this::parseField).collect(Collectors.toList());
      List<FieldInfo> required =
          fields.stream().filter(f -> f.required).collect(Collectors.toList());
      List<FieldInfo> optional =
          fields.stream().filter(f -> !f.required).collect(Collectors.toList());
      boolean needsToMap = senderTypes.contains(typeName);
      boolean isReceivable = receivableTypes.contains(typeName);
      // An extra field may be sent only on an extensible type that is itself sendable, and an
      // extensible, receivable type must preserve an undeclared field rather than drop it. The
      // two are independent — a type can need either, both, or neither. Either one means a
      // caller-built instance is not fully known up front, exactly like an optional field, so it
      // folds into hasOptionals below and reuses the same sender-mutable / receiver-immutable /
      // bidirectional-Builder split.
      boolean extensible = Boolean.TRUE.equals(node.get("extensible"));
      boolean needsExtrasSend = extensible && needsToMap;
      boolean needsExtrasCapture = extensible && isReceivable;
      boolean needsExtras = needsExtrasSend || needsExtrasCapture;
      boolean hasOptionals = !optional.isEmpty() || needsExtras;
      List<String> parentUnionRefs = reachableParents(typeName);

      // A type reachable only from outbound command params (senderTypes) is caller-owned start
      // to finish, so it keeps a single mutable class with fluent setters (the "else" branch
      // below, unchanged from before). A type reachable only from inbound results/events is
      // simplified the other way: since the caller never builds one, it gets no setters and no
      // public constructor at all — only the deserializer's. A type reachable from *both* is the
      // only case that must not expose mutation on a received instance: it becomes a fully
      // immutable value class, with a separate nested Builder (see appendBuilder) as the only way
      // to construct an outbound instance.
      boolean immutable = hasOptionals && isReceivable;
      boolean needsBuilder = immutable && needsToMap;

      // Nullable optional fields need a <field>Set presence flag (see below); a type with a
      // Builder needs a way for build() to state that flag explicitly rather than have it
      // re-derived from Optional.isPresent() (which cannot tell "explicitly set to null" apart
      // from "never set" — see appendConstructorAssignment).
      List<FieldInfo> nullableOptional =
          optional.stream().filter(f -> isNullable(f.typeRef)).collect(Collectors.toList());

      // Fields — an immutable type's fields (including their xSet presence flags) are final:
      // assigned once, in the single deserialization constructor, never mutated afterward.
      for (FieldInfo f : fields) {
        String jt = fieldJavaType(f, domain);
        sb.append(m)
            .append("private ")
            .append(f.required || immutable ? "final " : "")
            .append(jt)
            .append(" ")
            .append(f.name)
            .append(";\n");
        if (!f.required && isNullable(f.typeRef)) {
          // Tracks whether the field was ever explicitly set, independent of the value —
          // Optional<T> alone cannot distinguish "never set" from "explicitly set to null",
          // and toMap() needs that distinction to send an explicit null on the wire. Only needed
          // for fields the schema actually declares nullable; an optional field whose type is
          // never null-able has no legal "explicit null" wire state to represent.
          sb.append(m)
              .append("private ")
              .append(immutable ? "final " : "")
              .append("boolean ")
              .append(f.name)
              .append("Set;\n");
        }
      }
      // The "junk drawer" for a field the spec doesn't declare. Final and constructor-populated
      // whenever the type is receivable — its only value on a deserialized instance comes off
      // the wire; otherwise it is caller-populated directly via addExtension.
      if (needsExtras) {
        sb.append(m)
            .append("private final Map<String, Object> extensions")
            .append(needsExtrasCapture ? ";\n" : " = new LinkedHashMap<>();\n");
        // Every field this type declares, by wire key — the line between "declared" (typed
        // field) and "extra" (goes in the map above), used by both the outbound collision check
        // (addExtension) and the inbound capture (fromJson).
        sb.append(m).append("private static final Set<String> DEFINED_FIELDS =\n");
        sb.append(m)
            .append("    Set.of(")
            .append(
                fields.stream().map(f -> "\"" + f.wire + "\"").collect(Collectors.joining(", ")))
            .append(");\n");
      }
      if (!fields.isEmpty() || needsExtras) sb.append("\n");

      // User-facing constructor (required fields only) — sender-only types alone; an immutable
      // type has no way to be constructed except its Builder (if it has one) or the deserializer.
      if (hasOptionals && !immutable) {
        sb.append(m).append("public ").append(cls).append("(");
        sb.append(
            required.stream().map(f -> paramDecl(f, domain)).collect(Collectors.joining(", ")));
        sb.append(") {\n");
        for (FieldInfo f : required) {
          appendConstructorAssignment(sb, f, domain, m + "  ");
        }
        for (FieldInfo f : optional) {
          sb.append(m).append("  this.").append(f.name).append(" = Optional.empty();\n");
        }
        sb.append(m).append("}\n\n");
      }

      // Package-private constructor for ConstructorCoercer deserialization (not public API).
      // When there is a user-facing constructor (any record with optional fields gets one, even
      // if it ends up no-arg), this one is intentionally hidden. Skipped entirely when it would
      // be a no-op duplicate of that public constructor: the public ctor's params are exactly
      // `required`, and this one's are `required` (+ optional, + a needsBuilder SetOverride each,
      // + extensions when needsExtrasCapture) — identical only when there are no real optional
      // fields to add and no extras param either, which happens for a sender-only type whose only
      // reason for hasOptionals is needsExtrasSend (not receivable, so no "extensions" ctor
      // param), regardless of whether it has zero or several required fields.
      boolean deserCtorDuplicatesPublic =
          hasOptionals && !immutable && optional.isEmpty() && !needsExtrasCapture;
      if (!deserCtorDuplicatesPublic) {
        String deserCtorAccess = hasOptionals ? "" : "public ";
        sb.append(m).append(deserCtorAccess).append(cls).append("(");
        if (fields.isEmpty() && !needsExtrasCapture) {
          sb.append(") {}\n\n");
        } else {
          List<String> ctorParams =
              fields.stream()
                  .map(f -> paramDecl(f, domain))
                  .collect(Collectors.toCollection(ArrayList::new));
          if (needsBuilder) {
            for (FieldInfo f : nullableOptional) {
              ctorParams.add("Optional<Boolean> " + f.name + "SetOverride");
            }
          }
          if (needsExtrasCapture) {
            ctorParams.add("Map<String, Object> extensions");
          }
          sb.append(String.join(", ", ctorParams));
          sb.append(") {\n");
          for (FieldInfo f : fields) {
            appendConstructorAssignment(sb, f, domain, m + "  ", needsBuilder, isReceivable);
          }
          if (needsExtrasCapture) {
            // Copy rather than alias: when this constructor is called from a Builder's build(),
            // the argument is the Builder's own live, mutable map — a later addExtension() call
            // on a reused Builder must not be able to mutate an already-built instance out from
            // under it (the BiDi low-level behavioral contract requires a built/received instance
            // to stay immutable).
            sb.append(m).append("  this.extensions = new LinkedHashMap<>(extensions);\n");
          }
          sb.append(m).append("}\n\n");
        }
      }

      // Fluent setters for optional fields — sender-only types only. An immutable/receivable
      // type never exposes these; use its Builder to construct one instead.
      if (!immutable) {
        for (FieldInfo f : optional) {
          String baseType = resolveJavaType(f.typeRef, domain, true);
          sb.append(m)
              .append("public ")
              .append(cls)
              .append(" set")
              .append(capitalize(f.name))
              .append("(")
              .append(baseType)
              .append(" ")
              .append(f.name)
              .append(") {\n");
          appendRangeValidation(sb, f, f.name, true, m + "  ");
          sb.append(m)
              .append("  this.")
              .append(f.name)
              .append(" = Optional.ofNullable(")
              .append(f.name)
              .append(");\n");
          if (isNullable(f.typeRef)) {
            sb.append(m).append("  this.").append(f.name).append("Set = true;\n");
          }
          sb.append(m).append("  return this;\n");
          sb.append(m).append("}\n\n");
        }
        if (needsExtrasSend) {
          // An extra field may only be sent on an extensible type, and never one that shadows a
          // declared field — that would leave two representations of one key.
          sb.append(m)
              .append("public ")
              .append(cls)
              .append(" addExtension(String key, Object value) {\n");
          appendExtensionCollisionCheck(sb, m + "  ");
          sb.append(m).append("  this.extensions.put(key, value);\n");
          sb.append(m).append("  return this;\n");
          sb.append(m).append("}\n\n");
        }
      }

      // Getters
      for (FieldInfo f : fields) {
        String jt = fieldJavaType(f, domain);
        sb.append(m)
            .append("public ")
            .append(jt)
            .append(" get")
            .append(capitalize(f.name))
            .append("() {\n");
        sb.append(m).append("  return ").append(f.name).append(";\n");
        sb.append(m).append("}\n\n");
      }
      if (needsExtras) {
        sb.append(m).append("public Map<String, Object> getExtensions() {\n");
        sb.append(m).append("  return Collections.unmodifiableMap(extensions);\n");
        sb.append(m).append("}\n\n");
      }

      // toMap() only for types sent as command params
      if (needsToMap) {
        // Only a named-union parent declares toMap() on its interface (see generateUnion) — a
        // scalar-union-alias parent (e.g. input.Origin) declares toWireValue() instead, handled
        // separately below, so it must not count here or @Override would target a method that
        // isn't actually on that supertype.
        boolean overrides =
            parentUnionRefs.stream()
                .filter(r -> !isScalarUnionAlias(types.get(r)))
                .anyMatch(senderTypes::contains);
        if (overrides) sb.append(m).append("@Override\n");
        sb.append(m).append("public Map<String, Object> toMap() {\n");
        if (fields.isEmpty() && !needsExtrasSend) {
          sb.append(m).append("  return Collections.emptyMap();\n");
        } else {
          // The caller may still hold a list it passed in, so check what is about to be sent.
          for (FieldInfo f : fields) {
            appendListValidation(sb, f, domain, false, false, m + "  ");
          }
          sb.append(m).append("  Map<String, Object> map = new LinkedHashMap<>();\n");
          for (FieldInfo f : required) {
            String serExpr = serializeExpr(f.name, f.typeRef, domain, f.wire);
            // A required field can still legally hold null if the schema marks it nullable (e.g.
            // browser.SetDownloadBehaviorParameters.downloadBehavior) — the constructor already
            // allows this (see appendConstructorAssignment's isPrimitive(f.typeRef) || nullable
            // branch). serializeExpr's transform (.toMap()/.toString()/.toWireValue()) is a
            // method call on the field's own value and would NPE on that legal null; a plain
            // field reference (no transform — a primitive/already-wire-shaped value) never needs
            // the guard, since a null there serializes to a harmless JSON null either way.
            boolean nullable = f.typeRef != null && Boolean.TRUE.equals(f.typeRef.get("nullable"));
            sb.append(m).append("  map.put(\"").append(f.wire).append("\", ");
            if (nullable && !serExpr.equals(f.name)) {
              sb.append(f.name).append(" == null ? null : ").append(serExpr);
            } else {
              sb.append(serExpr);
            }
            sb.append(");\n");
          }
          for (FieldInfo f : optional) {
            if (isNullable(f.typeRef)) {
              // A field that was never set is omitted from the wire entirely; a field that was
              // explicitly set to null must serialize as an explicit null rather than also being
              // omitted, so presence (xSet) and value-nullability are checked separately. Only
              // fields the schema declares nullable get this treatment — an optional field whose
              // type is never null-able has no legal null wire state.
              String serExpr = serializeExpr(f.name + ".get()", f.typeRef, domain, f.wire);
              sb.append(m).append("  if (").append(f.name).append("Set) {\n");
              sb.append(m)
                  .append("    map.put(\"")
                  .append(f.wire)
                  .append("\", ")
                  .append(f.name)
                  .append(".isPresent() ? ")
                  .append(serExpr)
                  .append(" : null);\n");
              sb.append(m).append("  }\n");
            } else {
              String serExpr = serializeExpr("v", f.typeRef, domain, f.wire);
              sb.append(m)
                  .append("  ")
                  .append(f.name)
                  .append(".ifPresent(v -> map.put(\"")
                  .append(f.wire)
                  .append("\", ")
                  .append(serExpr)
                  .append("));\n");
            }
          }
          if (needsExtrasSend) {
            sb.append(m).append("  extensions.forEach(map::put);\n");
          }
          sb.append(m).append("  return Collections.unmodifiableMap(map);\n");
        }
        sb.append(m).append("}\n\n");

        // Implements a scalar-union alias's toWireValue() (see generateScalarUnionAlias) by
        // delegating to the toMap() just generated above — this type is that union's object arm.
        boolean implementsScalarUnion =
            parentUnionRefs.stream().anyMatch(r -> isScalarUnionAlias(types.get(r)));
        if (implementsScalarUnion) {
          sb.append(m).append("@Override\n");
          sb.append(m).append("public Object toWireValue() {\n");
          sb.append(m).append("  return toMap();\n");
          sb.append(m).append("}\n\n");
        }
      }

      if (needsBuilder) {
        appendBuilder(sb, cls, fields, required, optional, domain, m, needsExtras);
      }

      // A field whose spec name collides with a Java reserved word (e.g.
      // script.CallFunctionParameters'
      // "this", session.UserPromptHandler's "default") gets its Java identifier escaped
      // (escapeReserved) but keeps its original wire key. ConstructorCoercer matches JSON
      // properties to constructor parameters by exact name, so it can never find the wire key
      // "this" for a parameter named "this_" — that field would silently deserialize as absent.
      // fromJson reads every field by its wire key directly and calls the all-fields constructor,
      // bypassing that name-matching entirely; StaticInitializerCoercer picks up a class's own
      // "fromJson" ahead of ConstructorCoercer whenever one is present. A type that must preserve
      // undeclared fields on receipt needs the same bypass for the same reason: ConstructorCoercer
      // has no notion of "collect whatever's left over."
      boolean needsFromJson =
          fields.stream().anyMatch(f -> !f.name.equals(f.wire)) || needsExtrasCapture;
      if (needsFromJson) {
        appendFromJson(
            sb,
            cls,
            fields,
            domain,
            m,
            needsBuilder,
            nullableOptional,
            needsExtrasCapture,
            isReceivable && !extensible);
      }
    }

    // A caller-added extension must never shadow a declared field's wire key — that would leave
    // two representations of the same key with no defined precedence.
    private void appendExtensionCollisionCheck(StringBuilder sb, String bodyIndent) {
      sb.append(bodyIndent).append("if (DEFINED_FIELDS.contains(key)) {\n");
      sb.append(bodyIndent)
          .append(
              "  throw new BiDiException(\"Cannot add an extension for a declared field: \" +"
                  + " key);\n");
      sb.append(bodyIndent).append("}\n");
    }

    private void appendFromJson(
        StringBuilder sb,
        String cls,
        List<FieldInfo> fields,
        String domain,
        String m,
        boolean needsBuilder,
        List<FieldInfo> nullableOptional,
        boolean needsExtrasCapture,
        boolean warnOnUnknownFields) {
      sb.append("\n")
          .append(m)
          .append("private static ")
          .append(cls)
          .append(" fromJson(Map<String, Object> map) {\n");
      // ConverterFunctions.JSON, not a fresh new Json(): it registers a strict Long coercer and
      // StaticInitializerCoercer ahead of the shared, lenient defaults (see its own javadoc), so
      // an integer or enum field here is actually held to its declared type, not silently
      // accepted from a string/fraction or matched case-insensitively.
      sb.append(m).append("  Json json = ConverterFunctions.JSON;\n");
      // map.get() can't tell a missing key from an explicit null, so a required-nullable field
      // would otherwise pass with its key absent. ConstructorCoercer rejects that
      // (throwForMissingParameter); this keeps fromJson to the same contract.
      for (FieldInfo f : fields) {
        if (f.required) {
          sb.append(m).append("  if (!map.containsKey(\"").append(f.wire).append("\")) {\n");
          sb.append(m)
              .append("    throw new org.openqa.selenium.json.JsonException(")
              .append("\"Missing JSON value for ")
              .append(cls)
              .append(".")
              .append(f.wire)
              .append("\");\n");
          sb.append(m).append("  }\n");
        }
      }
      for (FieldInfo f : fields) {
        String decodeType =
            f.required ? resolveJavaType(f.typeRef, domain, true) : fieldJavaType(f, domain);
        sb.append(m)
            .append("  ")
            .append(decodeType)
            .append(" ")
            .append(f.name)
            .append(" = json.toType(json.toJson(map.get(\"")
            .append(f.wire)
            .append("\")), new TypeToken<")
            .append(decodeType)
            .append(">() {}.getType());\n");
      }
      List<String> ctorArgs =
          fields.stream().map(f -> f.name).collect(Collectors.toCollection(ArrayList::new));
      if (needsBuilder) {
        // The shared constructor's <field>SetOverride params exist so Builder.build() can state
        // explicit-null-vs-never-set for certain; fromJson has no such certainty (a missing key
        // and an absent Optional look identical here — a separate, pre-existing limitation), so
        // it always defers to the constructor's own Optional.isPresent()-derived fallback.
        for (int i = 0; i < nullableOptional.size(); i++) {
          ctorArgs.add("Optional.empty()");
        }
      }
      if (needsExtrasCapture) {
        // Anything present on the wire that isn't one of this type's declared fields is
        // preserved, not dropped, because the type is extensible.
        sb.append(m).append("  Map<String, Object> extensions = new LinkedHashMap<>();\n");
        sb.append(m).append("  for (Map.Entry<String, Object> entry : map.entrySet()) {\n");
        sb.append(m).append("    if (!DEFINED_FIELDS.contains(entry.getKey())) {\n");
        sb.append(m).append("      extensions.put(entry.getKey(), entry.getValue());\n");
        sb.append(m).append("    }\n");
        sb.append(m).append("  }\n");
        ctorArgs.add("extensions");
      } else if (warnOnUnknownFields) {
        // This type would otherwise deserialize through ConstructorCoercer, which honors
        // @WarnOnUnknownFields — but a reserved-word field (see generateRecord) forces this
        // custom fromJson instead, bypassing ConstructorCoercer entirely. Without this call an
        // undeclared response member would be silently dropped here with no warning at all,
        // unlike every other receivable, non-extensible generated type.
        sb.append(m)
            .append("  org.openqa.selenium.json.UnknownFieldsWarning.warnOnUnknownFields(")
            .append(cls)
            .append(".class, Set.of(")
            .append(
                fields.stream().map(f -> "\"" + f.wire + "\"").collect(Collectors.joining(", ")))
            .append("), map);\n");
      }
      sb.append(m)
          .append("  return new ")
          .append(cls)
          .append("(")
          .append(String.join(", ", ctorArgs))
          .append(");\n");
      sb.append(m).append("}\n");
    }

    // Generates a nested public Builder for a type used both to send command params and to
    // receive results/events (senderTypes ∩ receivableTypes) — the only case where a caller
    // needs a mutable way to construct an instance, while a received instance itself stays fully
    // immutable. All validation (required-field presence, const-value checks) lives in the outer
    // class's single constructor, which build() delegates to — so a Builder-constructed instance
    // is validated exactly like a deserialized one, through the same code path.
    private void appendBuilder(
        StringBuilder sb,
        String cls,
        List<FieldInfo> fields,
        List<FieldInfo> required,
        List<FieldInfo> optional,
        String domain,
        String m,
        boolean needsExtras) {
      sb.append(m)
          .append("public static Builder builder(")
          .append(
              required.stream().map(f -> paramDecl(f, domain)).collect(Collectors.joining(", ")))
          .append(") {\n");
      sb.append(m)
          .append("  return new Builder(")
          .append(required.stream().map(f -> f.name).collect(Collectors.joining(", ")))
          .append(");\n");
      sb.append(m).append("}\n\n");

      sb.append(m).append("public static final class Builder {\n\n");
      String bm = m + "  ";
      for (FieldInfo f : required) {
        sb.append(bm)
            .append("private final ")
            .append(fieldJavaType(f, domain))
            .append(" ")
            .append(f.name)
            .append(";\n");
      }
      for (FieldInfo f : optional) {
        String baseType = resolveJavaType(f.typeRef, domain, true);
        sb.append(bm).append("private ").append(baseType).append(" ").append(f.name).append(";\n");
        if (isNullable(f.typeRef)) {
          // Tracks whether setX was ever called, independent of the value passed — build() needs
          // this to tell the outer class's constructor that a null was explicit, not "never set"
          // (Optional.ofNullable(null) alone is indistinguishable from an untouched field).
          sb.append(bm).append("private boolean ").append(f.name).append("Set;\n");
        }
      }
      if (needsExtras) {
        sb.append(bm)
            .append("private final Map<String, Object> extensions = new LinkedHashMap<>();\n");
      }
      sb.append("\n");

      sb.append(bm)
          .append("private Builder(")
          .append(
              required.stream().map(f -> paramDecl(f, domain)).collect(Collectors.joining(", ")))
          .append(") {\n");
      for (FieldInfo f : required) {
        sb.append(bm).append("  this.").append(f.name).append(" = ").append(f.name).append(";\n");
      }
      sb.append(bm).append("}\n\n");

      for (FieldInfo f : optional) {
        String baseType = resolveJavaType(f.typeRef, domain, true);
        sb.append(bm)
            .append("public Builder set")
            .append(capitalize(f.name))
            .append("(")
            .append(baseType)
            .append(" ")
            .append(f.name)
            .append(") {\n");
        sb.append(bm).append("  this.").append(f.name).append(" = ").append(f.name).append(";\n");
        if (isNullable(f.typeRef)) {
          sb.append(bm).append("  this.").append(f.name).append("Set = true;\n");
        }
        sb.append(bm).append("  return this;\n");
        sb.append(bm).append("}\n\n");
      }

      if (needsExtras) {
        // An extra field may only be sent on an extensible type, and never one that shadows a
        // declared field — that would leave two representations of the same wire key.
        sb.append(bm).append("public Builder addExtension(String key, Object value) {\n");
        appendExtensionCollisionCheck(sb, bm + "  ");
        sb.append(bm).append("  this.extensions.put(key, value);\n");
        sb.append(bm).append("  return this;\n");
        sb.append(bm).append("}\n\n");
      }

      List<FieldInfo> nullableOptional =
          optional.stream().filter(f -> isNullable(f.typeRef)).collect(Collectors.toList());
      sb.append(bm).append("public ").append(cls).append(" build() {\n");
      sb.append(bm).append("  return new ").append(cls).append("(");
      List<String> buildArgs =
          fields.stream()
              .map(f -> f.required ? f.name : "Optional.ofNullable(" + f.name + ")")
              .collect(Collectors.toCollection(ArrayList::new));
      for (FieldInfo f : nullableOptional) {
        buildArgs.add("Optional.of(" + f.name + "Set)");
      }
      if (needsExtras) {
        buildArgs.add("extensions");
      }
      sb.append(String.join(", ", buildArgs));
      sb.append(");\n");
      sb.append(bm).append("}\n");
      sb.append(m).append("}\n");
    }

    /**
     * Recursively appends synthetic children of {@code ownerTypeName} as nested static classes.
     * {@code m} is the member-level indent (e.g. {@code " "} for a top-level class body).
     */
    @SuppressWarnings("unchecked")
    private void appendNestedSynthetics(
        StringBuilder sb, String ownerTypeName, String domain, String m) {
      List<String> children = syntheticChildren.get(ownerTypeName);
      if (children == null) return;

      for (String childName : children) {
        Map<String, Object> childNode = types.get(childName);
        if (childNode == null) continue;
        String label = str(childNode, "label");
        String kind = str(childNode, "kind");

        if ("record".equals(kind)) {
          List<String> parentRefs = reachableParents(childName);
          String implementsClause =
              parentRefs.isEmpty()
                  ? ""
                  : " implements "
                      + parentRefs.stream()
                          .map(r -> resolveRefToJavaClass(r, domain))
                          .collect(Collectors.joining(", "));
          // Same condition generateRecord() uses for a top-level type — a nested synthetic
          // record (e.g. emulation.MediaFeatures) is just as receivable as one, and was
          // silently missing this annotation, so an unknown field on it never warned.
          boolean childIsReceivable = receivableTypes.contains(childName);
          boolean childExtensible = Boolean.TRUE.equals(childNode.get("extensible"));
          List<Map<String, Object>> childRawFields =
              (List<Map<String, Object>>)
                  Optional.ofNullable(childNode.get("fields")).orElse(Collections.emptyList());
          boolean childHasReservedWordField =
              childRawFields.stream().map(this::parseField).anyMatch(f -> !f.name.equals(f.wire));
          boolean childWarnsOnUnknownFields =
              childIsReceivable && !childExtensible && !childHasReservedWordField;
          sb.append("\n").append(m);
          if (childWarnsOnUnknownFields) {
            sb.append("@WarnOnUnknownFields\n").append(m);
          }
          sb.append("public static class ").append(label).append(implementsClause).append(" {\n\n");
          appendRecordBody(sb, childName, childNode, domain, m + "  ");
          appendNestedSynthetics(sb, childName, domain, m + "  ");
          sb.append(m).append("}\n");

        } else if ("enum".equals(kind)) {
          // Not List<String> — see the matching comment on generateEnum()'s own cast. This is the
          // path emulation.MediaFeaturesGrid (synthetic, integer-valued) actually goes through —
          // see appendEnumBody's primitive-aware overload for why that matters here.
          List<?> values = (List<?>) Objects.requireNonNull(childNode.get("values"));
          String childPrimitive =
              childNode.containsKey("primitive") ? str(childNode, "primitive") : "string";
          sb.append("\n").append(m).append("public enum ").append(label).append(" {\n\n");
          appendEnumBody(sb, label, values, m + "  ", childPrimitive);
          sb.append(m).append("}\n");
        }
      }
    }

    private void appendConstructorAssignment(
        StringBuilder sb, FieldInfo f, String domain, String bodyIndent) {
      // Only ever called for the sender-only (never receivable) constructor — see its call site
      // — so no immutable-collection copy is needed here regardless.
      appendConstructorAssignment(sb, f, domain, bodyIndent, false, false);
    }

    // supportsSetOverride is true only for the all-fields constructor of a type that has a
    // Builder (immutable + sendable). That constructor is called from two places: the shared
    // JSON deserializer (which can never distinguish an explicit wire "null" from an absent key
    // once the value has collapsed to Optional.empty() — a separate, pre-existing limitation, out
    // of scope here) and Builder.build() (which knows for certain whether its setter was called,
    // independent of the value passed). The extra <field>SetOverride parameter lets build() state
    // that fact explicitly; it is Optional-typed so ConstructorCoercer's reflection-based matching
    // — which only requires non-Optional parameters to correspond to a real wire key — leaves it
    // untouched (defaulting to empty) when the constructor is invoked from deserialization.
    // Neither a List nor a Map field type is itself immutable — a caller (or a Builder reused
    // after build()) that kept its own reference to the collection it passed in could mutate a
    // supposedly-immutable received/built instance out from under it, and the field's own getter
    // would hand that same live, mutable reference to every future caller too. Copying into an
    // unmodifiable wrapper at construction closes both holes at once: the constructor no longer
    // aliases the caller's collection, and nothing reachable from the getter can mutate it either.
    // Returns null (not "varName") when no copy is needed, to distinguish "wrap this" from "no
    // wrapping applies" at the call site below.
    private String immutableCopyExpr(String varName, Map<String, Object> typeRef) {
      if (typeRef == null) return null;
      if (typeRef.containsKey("list")) {
        return "java.util.Collections.unmodifiableList(new java.util.ArrayList<>(" + varName + "))";
      }
      if (typeRef.containsKey("map")) {
        return "java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>("
            + varName
            + "))";
      }
      return null;
    }

    // The schema declares numeric bounds both on aliases (js-int/js-uint hold an "integer" to
    // JavaScript's safe-integer range, since the browser's own numeric type is a double) and on
    // the fields that use them (js-uint .ge 1). A field is held to both: the alias chain's bounds,
    // narrowed by each referencing node's own. Checked in the single constructor both directions
    // (an outbound caller-built value and an inbound deserialized one) share, so a value outside
    // the range is rejected identically either way, the same as appendConstValidation does for a
    // spec'd const value.
    private static final class Bounds {
      private java.math.BigDecimal min;
      private boolean exclusiveMin;
      private java.math.BigDecimal max;
      private boolean exclusiveMax;

      private boolean isEmpty() {
        return min == null && max == null;
      }
    }

    /** The "integer" or "number" a type ref resolves to through aliases, or null. */
    private String numericPrimitive(Map<String, Object> typeRef) {
      if (typeRef == null) return null;
      String primitive = str(typeRef, "primitive");
      if (primitive != null) {
        return "integer".equals(primitive) || "number".equals(primitive) ? primitive : null;
      }
      String ref = str(typeRef, "ref");
      Map<String, Object> named = ref != null ? types.get(ref) : null;
      if (named == null || !"alias".equals(str(named, "kind"))) return null;
      return numericPrimitive(mapField(named, "type"));
    }

    private Bounds bounds(Map<String, Object> typeRef) {
      Bounds bounds = new Bounds();
      if (typeRef == null || numericPrimitive(typeRef) == null) return bounds;
      String ref = str(typeRef, "ref");
      if (ref != null) {
        bounds = bounds(mapField(types.get(ref), "type"));
      }
      narrow(bounds, typeRef);
      return bounds;
    }

    // Each side keeps the tighter of the two; at a tie, the exclusive one.
    private static void narrow(Bounds bounds, Map<String, Object> node) {
      if (node.get("min") != null) {
        java.math.BigDecimal min = new java.math.BigDecimal(node.get("min").toString());
        boolean exclusive = Boolean.TRUE.equals(node.get("exclusiveMin"));
        int comparison = bounds.min == null ? 1 : min.compareTo(bounds.min);
        if (comparison > 0 || (comparison == 0 && exclusive)) {
          bounds.min = min;
          bounds.exclusiveMin = exclusive;
        }
      }
      if (node.get("max") != null) {
        java.math.BigDecimal max = new java.math.BigDecimal(node.get("max").toString());
        boolean exclusive = Boolean.TRUE.equals(node.get("exclusiveMax"));
        int comparison = bounds.max == null ? -1 : max.compareTo(bounds.max);
        if (comparison < 0 || (comparison == 0 && exclusive)) {
          bounds.max = max;
          bounds.exclusiveMax = exclusive;
        }
      }
    }

    // An inline union of a bare primitive arm and one or more ref arms — e.g.
    // script.NumberValue.value: a JSON number or a script.SpecialNumber — isn't a scalarUnion
    // (no "scalarValues"; that shape gets its own generated interface, see
    // generateScalarUnionAlias) and isn't a record/enum/list/map either, so resolveJavaType falls
    // back to plain Object for it. A typed representation for every such site is tracked as a
    // follow-up; until then, Object accepts anything that compiles — a Boolean where the schema
    // only allows a number or a SpecialNumber — silently. This enforces the wire contract that
    // full typing would otherwise give for free: the value must be an instance of at least one
    // declared arm.
    private void appendInlineUnionValidation(
        StringBuilder sb,
        FieldInfo f,
        String varName,
        String domain,
        boolean nullGuard,
        String bodyIndent) {
      if (f.typeRef == null
          || !f.typeRef.containsKey("union")
          || f.typeRef.containsKey("scalarValues")) {
        return;
      }
      @SuppressWarnings("unchecked")
      List<Map<String, Object>> arms = (List<Map<String, Object>>) f.typeRef.get("union");
      List<String> checks = new ArrayList<>();
      for (Map<String, Object> arm : arms) {
        if (arm.containsKey("primitive")) {
          checks.add(varName + " instanceof " + primitiveToJava(str(arm, "primitive"), true));
        } else if (arm.containsKey("ref")) {
          checks.add(varName + " instanceof " + resolveRefToJavaClass(str(arm, "ref"), domain));
        }
      }
      if (checks.isEmpty()) return;
      sb.append(bodyIndent).append("if (");
      if (nullGuard) {
        sb.append(varName).append(" != null && ");
      }
      sb.append("!(").append(String.join(" || ", checks)).append(")) {\n");
      sb.append(bodyIndent)
          .append("  throw new BiDiException(\"")
          .append(f.wire)
          .append(" must be one of its declared union types, got: \" + ")
          .append(varName)
          .append(");\n");
      sb.append(bodyIndent).append("}\n");
    }

    // The Java type of a list does not say everything the schema does about its elements:
    //  - A BiDi map is a list of fixed-length entries, which List<List<Object>> cannot express. The
    //    schema describes each position under "tuple".
    //  - An element that is an inline union is a plain Object.
    //  - Any List can hold a null. toMap() rejects that for every list as it converts the elements,
    //    so rejectNulls is only needed for a list that can be received.
    @SuppressWarnings("unchecked")
    private void appendListValidation(
        StringBuilder sb,
        FieldInfo f,
        String domain,
        boolean mayBeNull,
        boolean rejectNulls,
        String bodyIndent) {
      Map<String, Object> type = resolveAlias(f.typeRef);
      if (type == null || !type.containsKey("list")) return;
      Map<String, Object> element = mapField(type, "list");
      List<Map<String, Object>> tuple = (List<Map<String, Object>>) element.get("tuple");
      boolean union = element.containsKey("union") && !isScalarUnion(element);
      boolean nullCheckOnly = tuple == null && !union;
      if (nullCheckOnly && (!rejectNulls || isNullable(element))) return;

      String value = f.required ? f.name : f.name + ".get()";
      // Guarding a field already known to be non-null fails SpotBugs.
      List<String> guards = new ArrayList<>();
      if (mayBeNull) guards.add(f.name + " != null");
      if (!f.required) guards.add(f.name + ".isPresent()");
      String in = bodyIndent + "    ";
      if (!guards.isEmpty()) {
        sb.append(bodyIndent).append("if (").append(String.join(" && ", guards)).append(") ");
      } else {
        sb.append(bodyIndent);
      }
      sb.append("{\n");
      sb.append(bodyIndent)
          .append("  for (")
          .append(tuple != null ? "java.util.List<Object> entry" : "Object element")
          .append(" : ")
          .append(value)
          .append(") {\n");
      if (nullCheckOnly) {
        sb.append(in).append("if (element == null) {\n");
        sb.append(in)
            .append("  throw new BiDiException(\"")
            .append(f.wire)
            .append(" element must not be null\");\n");
        sb.append(in).append("}\n");
      } else if (tuple == null) {
        appendItemValidation(sb, f, element, "element", "element", domain, in);
      } else {
        sb.append(in)
            .append("if (entry == null || entry.size() != ")
            .append(tuple.size())
            .append(") {\n");
        sb.append(in)
            .append("  throw new BiDiException(\"")
            .append(f.wire)
            .append(" entries must have ")
            .append(tuple.size())
            .append(" items, got: \" + entry);\n");
        sb.append(in).append("}\n");
        for (int i = 0; i < tuple.size(); i++) {
          appendItemValidation(
              sb, f, tuple.get(i), "entry.get(" + i + ")", "entry item " + i, domain, in);
        }
      }
      sb.append(bodyIndent).append("  }\n");
      sb.append(bodyIndent).append("}\n");
    }

    // Holds an item whose Java type is Object to the type the schema declares for it.
    private void appendItemValidation(
        StringBuilder sb,
        FieldInfo f,
        Map<String, Object> type,
        String item,
        String label,
        String domain,
        String in) {
      Set<String> checks = new LinkedHashSet<>();
      Set<String> refs = new LinkedHashSet<>();
      collectItemChecks(type, item, domain, f, checks, refs);
      if (refs.size() > 1) {
        throw new IllegalStateException("Cannot tell which of " + refs + " a map is: " + f.wire);
      }
      String reject =
          "throw new BiDiException(\""
              + f.wire
              + " "
              + label
              + " must be one of its declared types, got: \" + "
              + item;
      // A ref arrives off the wire as a plain Map, which has to decode as that type.
      for (String ref : refs) {
        sb.append(in).append("if (").append(item).append(" instanceof java.util.Map) {\n");
        sb.append(in).append("  try {\n");
        sb.append(in)
            .append("    org.openqa.selenium.bidi.ConverterFunctions.JSON.convert(")
            .append(item)
            .append(", ")
            .append(ref)
            .append(".class);\n");
        sb.append(in).append("  } catch (RuntimeException e) {\n");
        sb.append(in).append("    ").append(reject).append(", e);\n");
        sb.append(in).append("  }\n");
        sb.append(in).append("} else ");
      }
      if (refs.isEmpty()) {
        sb.append(in);
      }
      sb.append("if (!(").append(String.join(" || ", checks)).append(")) {\n");
      sb.append(in).append("  ").append(reject).append(");\n");
      sb.append(in).append("}\n");
    }

    // One condition per type the item may hold, and the Java classes of those that are refs.
    @SuppressWarnings("unchecked")
    private void collectItemChecks(
        Map<String, Object> type,
        String item,
        String domain,
        FieldInfo f,
        Set<String> checks,
        Set<String> refs) {
      if (isNullable(type)) {
        checks.add(item + " == null");
      }
      Map<String, Object> resolved = resolveAlias(type);
      if (numericPrimitive(type) != null) {
        checks.add(numericCheck(type, item, f));
      } else if (resolved.containsKey("union") && !isScalarUnion(resolved)) {
        for (Map<String, Object> arm : (List<Map<String, Object>>) resolved.get("union")) {
          collectItemChecks(arm, item, domain, f, checks, refs);
        }
      } else if (resolved.containsKey("ref")) {
        String cls = resolveRefToJavaClass(str(resolved, "ref"), domain);
        checks.add(item + " instanceof " + cls);
        refs.add(cls);
      } else {
        checks.add(item + " instanceof " + primitiveToJava(str(resolved, "primitive"), true));
      }
    }

    // An Object item is boxed as whatever the caller wrote (a bare 1 is an Integer) or the JSON
    // parser produced (5.0 is a Double), so an integer is recognized by value, not by class. Its
    // bounds can be compared as doubles: each is a safe integer, which a double holds exactly.
    private String numericCheck(Map<String, Object> type, String item, FieldInfo f) {
      String operand = "((Number) " + item + ").doubleValue()";
      List<String> conditions = new ArrayList<>();
      conditions.add(item + " instanceof Number");
      if ("integer".equals(numericPrimitive(type))) {
        conditions.add("ConverterFunctions.isInteger((Number) " + item + ")");
      }
      Bounds bounds = bounds(type);
      if (bounds.min != null) {
        String limit = numericLiteral(bounds.min, false, f);
        conditions.add(operand + (bounds.exclusiveMin ? " > " : " >= ") + limit);
      }
      if (bounds.max != null) {
        String limit = numericLiteral(bounds.max, false, f);
        conditions.add(operand + (bounds.exclusiveMax ? " < " : " <= ") + limit);
      }
      return "(" + String.join(" && ", conditions) + ")";
    }

    /** Follows plain aliases; a scalar-union alias has a class of its own, so it stays a ref. */
    private Map<String, Object> resolveAlias(Map<String, Object> type) {
      while (type != null && type.containsKey("ref")) {
        Map<String, Object> named = types.get(str(type, "ref"));
        if (named == null || !"alias".equals(str(named, "kind")) || isScalarUnionAlias(named)) {
          return type;
        }
        type = mapField(named, "type");
      }
      return type;
    }

    private void appendRangeValidation(
        StringBuilder sb, FieldInfo f, String varName, boolean nullGuard, String bodyIndent) {
      appendRangeValidation(sb, f, varName, nullGuard ? varName + " != null" : null, bodyIndent);
    }

    private void appendRangeValidation(
        StringBuilder sb, FieldInfo f, String value, String guard, String bodyIndent) {
      String primitive = numericPrimitive(f.typeRef);
      Bounds bounds = bounds(f.typeRef);
      if (primitive == null || bounds.isEmpty()) return;
      boolean integer = "integer".equals(primitive);
      // A Number is compared as a double, and a failed comparison is the out-of-range test, so
      // NaN is rejected too; a long has no NaN, so its plain form reads more directly.
      String operand = integer ? value : value + ".doubleValue()";
      List<String> inRange = new ArrayList<>();
      List<String> outOfRange = new ArrayList<>();
      List<String> description = new ArrayList<>();
      if (bounds.min != null) {
        String limit = numericLiteral(bounds.min, integer, f);
        inRange.add(operand + (bounds.exclusiveMin ? " > " : " >= ") + limit);
        outOfRange.add(operand + (bounds.exclusiveMin ? " <= " : " < ") + limit);
        description.add((bounds.exclusiveMin ? "> " : ">= ") + bounds.min.toPlainString());
      }
      if (bounds.max != null) {
        String limit = numericLiteral(bounds.max, integer, f);
        inRange.add(operand + (bounds.exclusiveMax ? " < " : " <= ") + limit);
        outOfRange.add(operand + (bounds.exclusiveMax ? " >= " : " > ") + limit);
        description.add((bounds.exclusiveMax ? "< " : "<= ") + bounds.max.toPlainString());
      }
      String check =
          integer ? String.join(" || ", outOfRange) : "!(" + String.join(" && ", inRange) + ")";
      sb.append(bodyIndent).append("if (");
      if (guard != null) {
        sb.append(guard).append(" && ").append(integer ? "(" + check + ")" : check);
      } else {
        sb.append(check);
      }
      sb.append(") {\n");
      sb.append(bodyIndent)
          .append("  throw new BiDiException(\"")
          .append(f.wire)
          .append(" must be ")
          .append(String.join(" and ", description))
          .append(", got: \" + ")
          .append(value)
          .append(");\n");
      sb.append(bodyIndent).append("}\n");
    }

    private static String numericLiteral(java.math.BigDecimal bound, boolean integer, FieldInfo f) {
      if (!integer) return bound.toPlainString() + "d";
      try {
        return bound.longValueExact() + "L";
      } catch (ArithmeticException e) {
        throw new IllegalArgumentException(
            "Integer field " + f.wire + " has a non-integral bound: " + bound, e);
      }
    }

    private void appendConstructorAssignment(
        StringBuilder sb,
        FieldInfo f,
        String domain,
        String bodyIndent,
        boolean supportsSetOverride,
        boolean isReceivable) {
      if (f.required) {
        boolean nullable = f.typeRef != null && Boolean.TRUE.equals(f.typeRef.get("nullable"));
        appendConstValidation(sb, f, nullable, bodyIndent);
        // A non-nullable Number is still a reference: leave a null to the required check below.
        appendRangeValidation(sb, f, f.name, nullable || !isPrimitive(f.typeRef), bodyIndent);
        // Always null-guarded regardless of nullable/required: nullness itself is enforced right
        // below (Objects.requireNonNull, or simply allowed through for a nullable field) — this
        // only checks the value's shape when one is actually present, so a missing/null value
        // still gets that check's own, more specific message instead of this one's.
        appendInlineUnionValidation(sb, f, f.name, domain, true, bodyIndent);
        appendListValidation(sb, f, domain, true, isReceivable, bodyIndent);
        String copyExpr = isReceivable ? immutableCopyExpr(f.name, f.typeRef) : null;
        if (isPrimitive(f.typeRef) || nullable) {
          sb.append(bodyIndent)
              .append("this.")
              .append(f.name)
              .append(" = ")
              .append(f.name)
              .append(";\n");
        } else if (copyExpr != null) {
          sb.append(bodyIndent)
              .append("this.")
              .append(f.name)
              .append(" = ")
              .append(
                  immutableCopyExpr(
                      "Objects.requireNonNull(" + f.name + ", \"" + f.wire + " is required\")",
                      f.typeRef))
              .append(";\n");
        } else {
          sb.append(bodyIndent)
              .append("this.")
              .append(f.name)
              .append(" = Objects.requireNonNull(")
              .append(f.name)
              .append(", \"")
              .append(f.wire)
              .append(" is required\");\n");
        }
      } else {
        appendRangeValidation(
            sb,
            f,
            f.name + ".get()",
            f.name + " != null && " + f.name + ".isPresent()",
            bodyIndent);
        appendListValidation(sb, f, domain, true, isReceivable, bodyIndent);
        String copyExpr = isReceivable ? immutableCopyExpr("v", f.typeRef) : null;
        if (copyExpr != null) {
          // A plain (a != null ? a : Optional.empty()).map(...) infers fine on its own, but once
          // this whole expression is itself a constructor argument or ternary branch elsewhere,
          // the compiler can lose the assignment's target type to infer Optional.empty()'s type
          // parameter from — so the ternary is evaluated as its own statement into a local first,
          // where the field declaration itself pins the target type unambiguously.
          sb.append(bodyIndent)
              .append(fieldJavaType(f, domain))
              .append(" ")
              .append(f.name)
              .append("Value = ")
              .append(f.name)
              .append(" != null ? ")
              .append(f.name)
              .append(" : Optional.empty();\n");
          sb.append(bodyIndent)
              .append("this.")
              .append(f.name)
              .append(" = ")
              .append(f.name)
              .append("Value.map(v -> ")
              .append(copyExpr)
              .append(");\n");
        } else {
          sb.append(bodyIndent)
              .append("this.")
              .append(f.name)
              .append(" = ")
              .append(f.name)
              .append(" != null ? ")
              .append(f.name)
              .append(" : Optional.empty();\n");
        }
        if (isNullable(f.typeRef)) {
          sb.append(bodyIndent).append("this.").append(f.name).append("Set = ");
          if (supportsSetOverride) {
            sb.append(f.name)
                .append("SetOverride != null && ")
                .append(f.name)
                .append("SetOverride.isPresent() ? ")
                .append(f.name)
                .append("SetOverride.get() : this.")
                .append(f.name)
                .append(".isPresent();\n");
          } else {
            sb.append("this.").append(f.name).append(".isPresent();\n");
          }
        }
      }
    }

    // A const field's value is fixed by the spec; a caller-supplied (or, on deserialization,
    // remote-supplied) value that isn't the literal — or null, when the const is also nullable —
    // must be rejected locally rather than silently accepted. This is what lets a nullable const
    // (browsingContext.SetBypassCSPParameters.bypass,
    // emulation.SetScriptingEnabledParameters.enabled)
    // actually behave as "the literal or null" instead of any value of that type going unchecked.
    private void appendConstValidation(
        StringBuilder sb, FieldInfo f, boolean nullable, String bodyIndent) {
      if (f.typeRef == null || !f.typeRef.containsKey("const")) return;
      Object constValue = f.typeRef.get("const");
      String literal =
          constValue instanceof Boolean ? constValue.toString() : "\"" + constValue + "\"";
      String condition =
          nullable
              ? f.name + " != null && !Objects.equals(" + f.name + ", " + literal + ")"
              : "!Objects.equals(" + f.name + ", " + literal + ")";
      String suffix = nullable ? " or null, got: " : ", got: ";
      sb.append(bodyIndent).append("if (").append(condition).append(") {\n");
      sb.append(bodyIndent)
          .append(
              String.format(
                  "  throw new BiDiException(\"%s must be \" + %s + \"%s\" + %s);%n",
                  f.wire, literal, suffix, f.name));
      sb.append(bodyIndent).append("}\n");
    }

    // ─── Enum ─────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private void generateEnum(String typeName, Map<String, Object> node, Path outDir)
        throws IOException {

      String domain = domainOf(typeName);
      String pkg = domainPackage(domain);
      String cls = simpleNameOf(typeName);
      // Not every BiDi enum is made of strings — e.g. the CSS "grid" media feature is
      // defined as the number 0 or 1, which the JSON parser hands back as a Long. A
      // List<String> cast would throw a ClassCastException for that enum.
      List<?> values = (List<?>) Objects.requireNonNull(node.get("values"));
      String primitive = node.containsKey("primitive") ? str(node, "primitive") : "string";

      StringBuilder sb = new StringBuilder();
      sb.append(LICENSE);
      sb.append("package ").append(pkg).append(";\n\n");
      sb.append("import org.jetbrains.annotations.ApiStatus;\n");
      sb.append("import org.openqa.selenium.Beta;\n");
      sb.append("import org.openqa.selenium.bidi.BiDiException;\n\n");
      sb.append(API_JAVADOC);
      sb.append("@Beta\n");
      sb.append("@ApiStatus.Internal\n");
      sb.append("public enum ").append(cls).append(" {\n\n");
      appendEnumBody(sb, cls, values, "  ", primitive);
      sb.append("}\n");

      writeFile(outDir, pkg.replace('.', '/') + "/" + cls + ".java", sb.toString());
    }

    // Convenience overload for the (overwhelming majority) case of a string-valued enum — see
    // the primitive-aware overload below for why this isn't the only shape.
    private void appendEnumBody(StringBuilder sb, String cls, List<?> values, String m) {
      appendEnumBody(sb, cls, values, m, "string");
    }

    // Not every BiDi enum is string-valued on the wire — e.g. the CSS "grid" media feature is
    // spec'd as the integer 0 or 1 (emulation.MediaFeaturesGrid). {@code primitive} (the schema
    // node's own "primitive", defaulting to "string" when absent) decides the constant's actual
    // wire type, both outbound (toWireValue()) and inbound (fromJson's parameter type — read by
    // StaticInitializerCoercer via reflection, so declaring it Long rather than String is what
    // makes a JSON *number* token get read here instead of a string one). toString() stays
    // String-typed regardless, via String.valueOf(value) — java.lang.Enum already declares that
    // signature, and nothing here needs a wire-typed toString().
    private void appendEnumBody(
        StringBuilder sb, String cls, List<?> values, String m, String primitive) {
      boolean isLong = "integer".equals(primitive);
      String wireType = isLong ? "Long" : "String";
      for (int i = 0; i < values.size(); i++) {
        String v = String.valueOf(values.get(i));
        sb.append(m)
            .append(toEnumConstant(v))
            .append("(")
            .append(isLong ? v + "L" : "\"" + v + "\"")
            .append(")")
            .append(i < values.size() - 1 ? "," : ";")
            .append("\n");
      }
      sb.append("\n").append(m).append("private final ").append(wireType).append(" value;\n\n");
      sb.append(m).append(cls).append("(").append(wireType).append(" value) {\n");
      sb.append(m).append("  this.value = value;\n");
      sb.append(m).append("}\n\n");
      // The actual inbound-deserialization entry point — StaticInitializerCoercer (registered
      // via ConverterFunctions.JSON, ahead of the shared EnumCoercer) picks up exactly this
      // method by name. Matches exactly, not case-insensitively: the spec's own values are a
      // closed, case-sensitive vocabulary, and a received value outside it must be rejected, not
      // coerced into a guess.
      sb.append(m)
          .append("public static ")
          .append(cls)
          .append(" fromJson(")
          .append(wireType)
          .append(" s) {\n");
      sb.append(m).append("  for (").append(cls).append(" e : values()) {\n");
      sb.append(m).append("    if (e.value.equals(s)) return e;\n");
      sb.append(m).append("  }\n");
      sb.append(m)
          .append("  throw new BiDiException(\"Unknown ")
          .append(cls)
          .append(" value: \" + s);\n");
      sb.append(m).append("}\n\n");
      // The value put on the wire when this constant is serialized — see serializeExpr's "enum"
      // branch, which calls this rather than toString() for exactly that reason.
      sb.append(m).append("public Object toWireValue() {\n");
      sb.append(m).append("  return value;\n");
      sb.append(m).append("}\n\n");
      sb.append(m).append("@Override\n");
      sb.append(m).append("public String toString() {\n");
      sb.append(m).append("  return String.valueOf(value);\n");
      sb.append(m).append("}\n");
    }

    // ─── Union ────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private void generateUnion(String typeName, Map<String, Object> node, Path outDir)
        throws IOException {

      String domain = domainOf(typeName);
      String pkg = domainPackage(domain);
      String cls = simpleNameOf(typeName);
      // Every union variant is discovered structurally below (from the selector), not from this
      // list directly — the check is only here to fail loudly if a "union" node is missing it.
      Objects.requireNonNull(node.get("variants"), () -> typeName + ": union node has no variants");
      Map<String, Object> selector = mapField(node, "selector");

      StringBuilder sb = new StringBuilder();
      sb.append(LICENSE);
      sb.append("package ").append(pkg).append(";\n\n");
      // Always import all utilities that inner static classes (nested synthetics) may use.
      sb.append("import java.util.Collections;\n");
      sb.append("import java.util.LinkedHashMap;\n");
      sb.append("import java.util.Map;\n");
      sb.append("import java.util.Objects;\n");
      sb.append("import java.util.Optional;\n");
      sb.append("import org.jetbrains.annotations.ApiStatus;\n");
      sb.append("import org.jspecify.annotations.Nullable;\n");
      sb.append("import org.openqa.selenium.Beta;\n");
      sb.append("import org.openqa.selenium.bidi.BiDiException;\n");
      sb.append("import org.openqa.selenium.bidi.ConverterFunctions;\n");
      sb.append("import org.openqa.selenium.json.Json;\n");
      sb.append("import org.openqa.selenium.json.TypeToken;\n");
      sb.append("import org.openqa.selenium.json.WarnOnUnknownFields;\n\n");
      sb.append(API_JAVADOC);
      sb.append("@Beta\n");
      sb.append("@ApiStatus.Internal\n");
      // Unions are interfaces, not abstract classes: a union can itself be a variant of more
      // than one other union (e.g. PrimitiveProtocolValue is a member of both RemoteValue and
      // LocalValue), which only interface-to-interface "extends" can express — a class can only
      // ever have one superclass.
      List<String> parentUnionRefs = reachableParents(typeName);
      String extendsClause =
          parentUnionRefs.isEmpty()
              ? ""
              : " extends "
                  + parentUnionRefs.stream()
                      .map(r -> resolveRefToJavaClass(r, domain))
                      .collect(Collectors.joining(", "));
      sb.append("public interface ").append(cls).append(extendsClause).append(" {\n\n");
      if (senderTypes.contains(typeName)) {
        sb.append("  Map<String, Object> toMap();\n\n");
      }

      sb.append("  @SuppressWarnings(\"unchecked\")\n");
      sb.append("  public static ").append(cls).append(" fromMap(Map<String, Object> map) {\n");

      if (selector != null && selector.containsKey("by")) {
        // Discriminated union — dispatch on a shared field value
        String byField = str(selector, "by");
        List<Map<String, Object>> selectorVariants =
            (List<Map<String, Object>>) selector.get("variants");
        String defaultRef = str(selector, "default");

        sb.append("    Object discriminator = map.get(\"").append(byField).append("\");\n");

        if (selectorVariants != null) {
          for (Map<String, Object> sv : selectorVariants) {
            Object value = sv.get("value");
            String variantRef = str(sv, "ref");
            String variantClass = resolveRefToJavaClass(variantRef, domain);
            // A discriminator value isn't always a string (e.g.
            // bluetooth.HandleRequestDevicePromptParameters dispatches on a boolean "accept"
            // field) — the deserialized map value is a real Boolean there, so comparing it
            // against a quoted string literal via String#equals would never match. Emit a literal
            // of the value's own type instead of always quoting it. A numeric discriminator is
            // the same story: Selenium's JSON parser (see JsonInput#nextNumber, also used to read
            // this very schema) materializes an integer wire value as Long and a decimal one as
            // Double — never String — so it needs a real numeric literal (with the matching L/d
            // suffix) rather than a quoted comparison too.
            String test;
            if (value == null) {
              test = "discriminator == null";
            } else if (value instanceof Boolean) {
              test = "Objects.equals(discriminator, " + value + ")";
            } else if (value instanceof Long) {
              test = "Objects.equals(discriminator, " + value + "L)";
            } else if (value instanceof Double) {
              test = "Objects.equals(discriminator, " + value + "d)";
            } else {
              test = "\"" + value + "\".equals(discriminator)";
            }
            sb.append("    if (").append(test).append(")\n");
            appendFromMapReturn(sb, cls, variantRef, variantClass, domain, "      ");
          }
        }
        if (defaultRef != null) {
          String defaultClass = resolveRefToJavaClass(defaultRef, domain);
          appendFromMapReturn(sb, cls, defaultRef, defaultClass, domain, "    ");
        } else {
          sb.append("    throw new BiDiException(\"Unknown ")
              .append(cls)
              .append(" discriminator '\" + discriminator + \"'\");\n");
        }

      } else if (selector != null && selector.containsKey("ordered")) {
        // Structural union — dispatch on required field presence (schema-specified order)
        List<Map<String, Object>> ordered = (List<Map<String, Object>>) selector.get("ordered");
        for (Map<String, Object> arm : ordered) {
          String armRef = str(arm, "ref");
          List<String> requires = (List<String>) arm.get("requires");
          String armClass = resolveRefToJavaClass(armRef, domain);
          if (requires != null && !requires.isEmpty()) {
            String condition =
                requires.stream()
                    .map(k -> "map.containsKey(\"" + k + "\")")
                    .collect(Collectors.joining(" && "));
            sb.append("    if (").append(condition).append(")\n");
            appendFromMapReturn(sb, cls, armRef, armClass, domain, "      ");
          }
        }
        sb.append("    throw new BiDiException(\"Cannot determine ")
            .append(cls)
            .append(" variant from fields: \" + map.keySet());\n");

      } else {
        sb.append("    throw new BiDiException(\"Cannot deserialize ").append(cls).append("\");\n");
      }

      sb.append("  }\n\n");

      // The shared JSON deserializer (org.openqa.selenium.json.StaticInitializerCoercer) only
      // recognizes a static factory method named exactly "fromJson", not "fromMap" — without
      // this, a union type nested as a field inside another generated class (e.g. Initiator
      // inside network.BeforeRequestSentParameters) falls through to a generic reflection-based
      // coercer that tries to call the implicit no-arg constructor every class gets, including
      // this abstract one, and always throws InstantiationException. fromMap stays the public,
      // toMap-symmetric API; this just gives the shared infra a hook it can actually find.
      sb.append("  private static ").append(cls).append(" fromJson(Map<String, Object> map) {\n");
      sb.append("    return fromMap(map);\n");
      sb.append("  }\n");

      // Synthetic variant records/enums as nested static classes
      appendNestedSynthetics(sb, typeName, domain, "  ");

      sb.append("}\n");
      writeFile(outDir, pkg.replace('.', '/') + "/" + cls + ".java", sb.toString());
    }

    // ─── Scalar union (alias) ────────────────────────────────────

    /**
     * A union with a bare-scalar arm alongside an object arm (today, only input.Origin: the
     * literals "viewport"/"pointer", or an input.ElementOrigin) has no name of its own in the
     * schema — it's carried as an alias's inline type, not a named "union" node — so it never went
     * through generateUnion, and previously resolved to a bare, unchecked Object. This gives it the
     * same interface-per-union treatment as a named union: a generated interface, implemented by
     * both the object arm (the record already generated for the ref arm — see appendRecordBody's
     * toWireValue() override) and a nested Literal enum for the bare-scalar arm, reusing
     * appendEnumBody exactly like any other generated enum.
     */
    @SuppressWarnings("unchecked")
    private void generateScalarUnionAlias(String typeName, Map<String, Object> node, Path outDir)
        throws IOException {

      String domain = domainOf(typeName);
      String pkg = domainPackage(domain);
      String cls = simpleNameOf(typeName);
      Map<String, Object> type = mapField(node, "type");
      List<?> scalarValues = (List<?>) Objects.requireNonNull(type.get("scalarValues"));
      List<Map<String, Object>> unionArms = (List<Map<String, Object>>) type.get("union");
      String refArm =
          unionArms.stream()
              .map(a -> str(a, "ref"))
              .filter(Objects::nonNull)
              .findFirst()
              .orElse(null);
      String refClass = refArm != null ? resolveRefToJavaClass(refArm, domain) : null;

      StringBuilder sb = new StringBuilder();
      sb.append(LICENSE);
      sb.append("package ").append(pkg).append(";\n\n");
      sb.append("import java.util.Map;\n");
      sb.append("import org.jetbrains.annotations.ApiStatus;\n");
      sb.append("import org.openqa.selenium.Beta;\n");
      sb.append("import org.openqa.selenium.bidi.BiDiException;\n");
      sb.append("import org.openqa.selenium.bidi.ConverterFunctions;\n\n");
      sb.append(API_JAVADOC);
      sb.append("@Beta\n");
      sb.append("@ApiStatus.Internal\n");
      sb.append("public interface ").append(cls).append(" {\n\n");
      sb.append("  Object toWireValue();\n\n");

      // Inbound: dispatch on the raw JSON value's own shape — a bare scalar (checked against the
      // spec's closed vocabulary by Literal.fromJson below) or an object (decoded as the ref
      // arm). Named fromJson, not fromMap: StaticInitializerCoercer only recognizes that exact
      // name (see the matching comment on generateUnion's own fromJson wrapper).
      sb.append("  @SuppressWarnings(\"unchecked\")\n");
      sb.append("  static ").append(cls).append(" fromJson(Object raw) {\n");
      sb.append("    if (raw instanceof String) {\n");
      sb.append("      return Literal.fromJson((String) raw);\n");
      sb.append("    }\n");
      if (refClass != null) {
        sb.append("    if (raw instanceof Map) {\n");
        sb.append("      return (")
            .append(cls)
            .append(") (Object) ConverterFunctions.fromMap(")
            .append(refClass)
            .append(".class).apply((Map<String, Object>) raw);\n");
        sb.append("    }\n");
      }
      sb.append("    throw new BiDiException(\"Expected a string or an object for ")
          .append(cls)
          .append(", got: \" + raw);\n");
      sb.append("  }\n\n");

      // The bare-literal arms as a real Java enum — same shape (fromJson/toString/toWireValue)
      // every other generated enum already has, so it picks up StaticInitializerCoercer and
      // ConverterFunctions.JSON's strict handling identically, with no special-casing needed here.
      // appendEnumBody's own toWireValue() (returning its String value) already satisfies this
      // interface's toWireValue() contract — no separate override needed.
      sb.append("  enum Literal implements ").append(cls).append(" {\n\n");
      appendEnumBody(sb, "Literal", scalarValues, "    ");
      sb.append("  }\n");

      sb.append("}\n");
      writeFile(outDir, pkg.replace('.', '/') + "/" + cls + ".java", sb.toString());
    }

    // Emits a `return ConverterFunctions.fromMap(...).apply(map);` line inside a union's fromMap().
    // Always casts through Object: some dispatch targets (multi-parent variants or indirect
    // subtypes) do not statically extend the union class, but are valid protocol representations.
    // The @SuppressWarnings("unchecked") on the enclosing fromMap() covers the cast.
    private void appendFromMapReturn(
        StringBuilder sb,
        String unionCls,
        String variantRef,
        String variantClass,
        String domain,
        String indent) {
      sb.append(indent)
          .append("return (")
          .append(unionCls)
          .append(")(Object) ConverterFunctions.fromMap(")
          .append(variantClass)
          .append(".class).apply(map);\n");
    }

    // ═══════════════════════════════════════════════════════════════
    // Type resolution
    // ═══════════════════════════════════════════════════════════════

    private String resolveJavaType(Map<String, Object> typeRef, String contextDomain, boolean box) {
      if (typeRef == null) return "Object";
      if (typeRef.containsKey("primitive")) {
        return primitiveToJava(str(typeRef, "primitive"), box);
      }
      if (typeRef.containsKey("const")) {
        // A const's Java type must reflect its actual wire type (e.g. the boolean literal in
        // browsingContext.SetBypassCSPParameters.bypass), not always String — most consts are
        // fixed discriminator strings, but a nullable const can be a caller-settable boolean.
        Object constValue = typeRef.get("const");
        if (constValue instanceof Boolean) {
          return primitiveToJava("boolean", box);
        }
        return "String";
      }
      if (typeRef.containsKey("ref")) {
        return resolveRefType(str(typeRef, "ref"), contextDomain, box);
      }
      if (typeRef.containsKey("list")) {
        @SuppressWarnings("unchecked")
        Map<String, Object> elem = (Map<String, Object>) typeRef.get("list");
        return "java.util.List<" + resolveJavaType(elem, contextDomain, true) + ">";
      }
      if (typeRef.containsKey("map")) {
        @SuppressWarnings("unchecked")
        Map<String, Object> val = (Map<String, Object>) typeRef.get("map");
        return "java.util.Map<String, " + resolveJavaType(val, contextDomain, true) + ">";
      }
      return "Object"; // inline union or unhandled shape
    }

    private String resolveRefType(String ref, String contextDomain, boolean box) {
      Map<String, Object> node = types.get(ref);
      if (node == null) return resolveRefToJavaClass(ref, contextDomain);
      String kind = str(node, "kind");
      if ("alias".equals(kind)) {
        // A scalar-union alias (e.g. input.Origin) gets its own generated interface — see
        // generateScalarUnionAlias — unlike an ordinary alias, which resolves inline with no
        // class of its own.
        if (isScalarUnionAlias(node)) {
          return resolveRefToJavaClass(ref, contextDomain);
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> aliasType = (Map<String, Object>) node.get("type");
        return aliasType != null ? resolveJavaType(aliasType, contextDomain, box) : "Object";
      }
      return resolveRefToJavaClass(ref, contextDomain);
    }

    private String resolveRefToJavaClass(String ref, String contextDomain) {
      Map<String, Object> node = types.get(ref);
      if (node != null && Boolean.TRUE.equals(node.get("synthetic"))) {
        // Synthetic types are nested inside their owner — e.g. DownloadEndParams.CanceledParams
        String ownerRef = str(node, "owner");
        String label = str(node, "label");
        if (ownerRef != null && label != null) {
          return resolveRefToJavaClass(ownerRef, contextDomain) + "." + label;
        }
      }
      String refDomain = domainOf(ref);
      String simpleName = simpleNameOf(ref);
      if (refDomain.equals(contextDomain)) {
        return simpleName;
      }
      return domainPackage(refDomain) + "." + simpleName;
    }

    private String fieldJavaType(FieldInfo f, String domain) {
      if (!f.required) {
        return "Optional<" + resolveJavaType(f.typeRef, domain, true) + ">";
      }
      // A required field that is also nullable (schema T / null) must be boxed even though it's
      // required: null has no representation in a primitive, so a required+nullable primitive
      // field (e.g. a nullable long) has to become its wrapper type (Long) or callers could never
      // actually pass null despite @Nullable saying they can, and ConstructorCoercer would crash
      // trying to pass null to a primitive constructor parameter during deserialization.
      return resolveJavaType(f.typeRef, domain, isNullable(f.typeRef));
    }

    // A required field whose value may still legitimately be null (schema T / null) needs
    // @Nullable on its constructor parameter: ConstructorCoercer's null-value check
    // (org.openqa.selenium.json.ConstructorCoercer#isNullable) reads it off the parameter's
    // annotated type to allow a present key with a null value through, distinct from the
    // key-presence check that "required" already governs.
    private String paramDecl(FieldInfo f, String domain) {
      String jt = fieldJavaType(f, domain);
      return f.required && isNullable(f.typeRef)
          ? annotateNullable(jt) + " " + f.name
          : jt + " " + f.name;
    }

    // @Nullable is TYPE_USE-only, so on a qualified/generic type it must sit directly before the
    // simple name (java.util.@Nullable List<Info>), not before the whole reference — javac
    // rejects the latter placement.
    private String annotateNullable(String javaType) {
      int generic = javaType.indexOf('<');
      String head = generic >= 0 ? javaType.substring(0, generic) : javaType;
      String tail = generic >= 0 ? javaType.substring(generic) : "";
      int dot = head.lastIndexOf('.');
      if (dot >= 0) {
        return head.substring(0, dot + 1) + "@Nullable " + head.substring(dot + 1) + tail;
      }
      return "@Nullable " + head + tail;
    }

    /** True when the type ref maps to a Java value type (long, boolean) that cannot be null. */
    private boolean isPrimitive(Map<String, Object> typeRef) {
      if (typeRef == null) return false;
      String prim = str(typeRef, "primitive");
      if ("boolean".equals(prim) || "integer".equals(prim)) return true;
      // A non-nullable boolean const (e.g. bluetooth.HandleRequestDevicePromptParameters.accept)
      // resolves to the unboxed "boolean" Java type, same as a plain boolean primitive field —
      // it must be treated the same way here so the constructor doesn't null-check a value that
      // can never be null.
      if (typeRef.get("const") instanceof Boolean) return true;
      // Follow aliases (e.g. js-uint → { primitive: "integer" })
      String ref = str(typeRef, "ref");
      if (ref != null) {
        Map<String, Object> node = types.get(ref);
        if (node != null && "alias".equals(str(node, "kind"))) {
          @SuppressWarnings("unchecked")
          Map<String, Object> inner = (Map<String, Object>) node.get("type");
          return isPrimitive(inner);
        }
      }
      return false;
    }

    /** True when the schema declares this type ref's value as nullable ({@code T / null}). */
    private boolean isNullable(Map<String, Object> typeRef) {
      if (typeRef == null) return false;
      if (Boolean.TRUE.equals(typeRef.get("nullable"))) return true;
      // Follow aliases, same as isPrimitive.
      String ref = str(typeRef, "ref");
      if (ref != null) {
        Map<String, Object> node = types.get(ref);
        if (node != null && "alias".equals(str(node, "kind"))) {
          @SuppressWarnings("unchecked")
          Map<String, Object> inner = (Map<String, Object>) node.get("type");
          return isNullable(inner);
        }
      }
      return false;
    }

    private String serializeExpr(
        String varName, Map<String, Object> typeRef, String domain, String wire) {
      return serializeExpr(varName, typeRef, domain, wire, 0);
    }

    // depth picks each list/map level's own stream lambda variable name ("e0", "e1", ...): a
    // nested container (List<List<T>>, Map<String, List<T>>, ...) recurses into itself, and two
    // lambdas nested inside one another can't reuse the same parameter name — javac rejects it as
    // already defined, unlike an ordinary block-scoped local. depth=0 keeps the common,
    // non-nested case's variable named plain "e".
    private String serializeExpr(
        String varName, Map<String, Object> typeRef, String domain, String wire, int depth) {
      if (typeRef == null) return varName;
      if (typeRef.containsKey("primitive") || typeRef.containsKey("const")) return varName;
      if (typeRef.containsKey("ref")) {
        String resolvedKind = resolvedKindOf(str(typeRef, "ref"));
        // Not .toString(): an enum isn't always string-valued on the wire (see appendEnumBody's
        // primitive-aware overload) — toWireValue() returns whichever type the spec declares.
        if ("enum".equals(resolvedKind)) return varName + ".toWireValue()";
        if ("record".equals(resolvedKind) || "union".equals(resolvedKind)) {
          return varName + ".toMap()";
        }
        if ("scalarUnion".equals(resolvedKind)) {
          // Polymorphic: the value is either a bare-literal Literal enum constant or an object
          // implementor — toWireValue() (see generateScalarUnionAlias) picks the right one.
          return varName + ".toWireValue()";
        }
        // alias: recurse through
        Map<String, Object> aliasNode = types.get(str(typeRef, "ref"));
        if (aliasNode != null && "alias".equals(str(aliasNode, "kind"))) {
          @SuppressWarnings("unchecked")
          Map<String, Object> inner = (Map<String, Object>) aliasNode.get("type");
          return serializeExpr(varName, inner, domain, wire, depth);
        }
        return varName;
      }
      if (typeRef.containsKey("list")) {
        // Recurse on the element's own type ref — not just its one-level "kind" — so a
        // record/union/enum/scalarUnion nested arbitrarily deep (List<List<Record>>,
        // Map<String, List<Union>>, ...) is transformed at every level, not just the first. A
        // record/union element left unconverted here falls back to Selenium's generic
        // reflective bean serializer when the whole structure is later written as JSON, which
        // (among other correctness problems) serializes an extensible type's extras under a
        // literal "extensions" property instead of flattening them via its own toMap().
        @SuppressWarnings("unchecked")
        Map<String, Object> elem = (Map<String, Object>) typeRef.get("list");
        String e = "e" + (depth == 0 ? "" : depth);
        // Recursing with the null-checked expression as the base (rather than bare e, then
        // deciding afterward whether to add a check) means every further transform — .toMap(),
        // .toWireValue(), a nested list/map — is naturally built on top of the checked value, and
        // the check still applies even when the element needs no further transform at all: that
        // was this branch's old short-circuit, and it's exactly the case that let
        // Arrays.asList((String) null) through untouched into "handles":[null]. No list element
        // anywhere in the schema is declared nullable, so — same as a missing required field — a
        // caller-supplied null here is a contract violation, not a legal wire null.
        String checkedElem =
            "java.util.Objects.requireNonNull("
                + e
                + ", \""
                + wire
                + " element must not be null\")";
        String elemExpr = serializeExpr(checkedElem, elem, domain, wire, depth + 1);
        return varName
            + ".stream().map("
            + e
            + " -> "
            + elemExpr
            + ").collect(java.util.stream.Collectors.toList())";
      }
      if (typeRef.containsKey("map")) {
        // resolveJavaType already resolves a "map" typeRef to java.util.Map<String, V> (see
        // above) — without this branch, a Map<String, SomeRecord/SomeUnion/SomeEnum> field would
        // be put on the wire as raw Java objects instead of their wire-compatible shape. Map
        // keys are always wire strings (a JSON object key), so only the value is transformed —
        // recursively, same reasoning as the list branch above (including the same null-value
        // rejection, for the same reason).
        @SuppressWarnings("unchecked")
        Map<String, Object> val = (Map<String, Object>) typeRef.get("map");
        String e = "e" + (depth == 0 ? "" : depth);
        String checkedVal =
            "java.util.Objects.requireNonNull("
                + e
                + ".getValue(), \""
                + wire
                + " value must not be null\")";
        String valExpr = serializeExpr(checkedVal, val, domain, wire, depth + 1);
        return varName
            + ".entrySet().stream().collect(java.util.stream.Collectors.toMap("
            + "java.util.Map.Entry::getKey, "
            + e
            + " -> "
            + valExpr
            + ", (a, b) -> b, "
            + "java.util.LinkedHashMap::new))";
      }
      return varName;
    }

    private String resolvedKindOf(String ref) {
      Map<String, Object> node = types.get(ref);
      if (node == null) return "unknown";
      String kind = str(node, "kind");
      if ("alias".equals(kind)) {
        @SuppressWarnings("unchecked")
        Map<String, Object> inner = (Map<String, Object>) node.get("type");
        return inner != null ? resolvedKindFromTypeRef(inner) : "unknown";
      }
      return kind;
    }

    private String resolvedKindFromTypeRef(Map<String, Object> typeRef) {
      if (typeRef == null) return "unknown";
      if (typeRef.containsKey("ref")) return resolvedKindOf(str(typeRef, "ref"));
      if (isScalarUnion(typeRef)) return "scalarUnion";
      if (typeRef.containsKey("primitive") || typeRef.containsKey("const")) return "primitive";
      if (typeRef.containsKey("list")) return "list";
      if (typeRef.containsKey("map")) return "map";
      return "unknown";
    }

    // A union with a bare-scalar arm alongside an object (ref) arm — e.g. input.Origin:
    // "viewport" / "pointer" / input.ElementOrigin. The schema always reaches this shape through
    // an alias (project_bidi_schema.mjs never hoists it to a named union), carrying the closed
    // set of literal values a bare scalar may take (scalarValues) alongside the union arms.
    private boolean isScalarUnion(Map<String, Object> typeRef) {
      return typeRef != null && typeRef.containsKey("union") && typeRef.containsKey("scalarValues");
    }

    private boolean isScalarUnionAlias(Map<String, Object> node) {
      return node != null
          && "alias".equals(str(node, "kind"))
          && isScalarUnion(mapField(node, "type"));
    }

    private String resolveEventMapper(Map<String, Object> paramsRef, String contextDomain) {
      String javaType = resolveJavaType(paramsRef, contextDomain, true);
      if (paramsRef.containsKey("ref")) {
        String resolvedKind = resolvedKindOf(str(paramsRef, "ref"));
        if ("union".equals(resolvedKind)) {
          return javaType + "::fromMap";
        }
      }
      return "ConverterFunctions.fromMap(" + javaType + ".class)";
    }

    private String resolveCommandResultArg(Map<String, Object> resultRef, String contextDomain) {
      if (resultRef == null) return null;
      if (resultRef.containsKey("list") || resultRef.containsKey("map")) {
        // A raw Class token (e.g. List.class) erases the element/value type at runtime, so the
        // shared JSON coercer (which resolves List<Foo>/Map<String, Foo> generically off a real
        // java.lang.reflect.Type — see CollectionCoercer/MapCoercer) would have no way to know
        // what to coerce each element/value into. TypeToken captures that generic signature as an
        // actual Type, matching the same resolveJavaType string already used for this method's
        // declared return type, so the two can never drift out of sync.
        String containerType = resolveJavaType(resultRef, contextDomain, true);
        return "new org.openqa.selenium.json.TypeToken<" + containerType + ">() {}.getType()";
      }
      String javaType = resolveJavaType(resultRef, contextDomain, true);
      if (resultRef.containsKey("ref")) {
        String resolvedKind = resolvedKindOf(str(resultRef, "ref"));
        if ("union".equals(resolvedKind)) {
          return "input -> {\n"
              + "      @SuppressWarnings(\"unchecked\")\n"
              + "      java.util.Map<String, Object> m ="
              + " (java.util.Map<String, Object>) input;\n"
              + "      return "
              + javaType
              + ".fromMap(m);\n"
              + "    }";
        }
      }
      if (resultRef.containsKey("primitive") || resultRef.containsKey("const")) {
        String prim = str(resultRef, "primitive");
        if ("boolean".equals(prim)) return "Boolean.class";
        if ("integer".equals(prim)) return "Long.class";
        if ("number".equals(prim)) return "Number.class";
        return "String.class";
      }
      return javaType + ".class";
    }

    // ═══════════════════════════════════════════════════════════════
    // Parsing helpers
    // ═══════════════════════════════════════════════════════════════

    private FieldInfo parseField(Map<String, Object> raw) {
      String rawName = str(raw, "name");
      String wire = str(raw, "wire");
      // Escape Java reserved words used as field names in the spec (e.g. "this").
      String name = escapeReserved(rawName);
      boolean required = Boolean.TRUE.equals(raw.get("required"));
      @SuppressWarnings("unchecked")
      Map<String, Object> type = (Map<String, Object>) raw.get("type");
      // wire key stays as the original spec name for JSON serialization
      return new FieldInfo(name, wire != null ? wire : rawName, required, type);
    }

    // A vendor section declares fields that a vendor adds to a spec type (e.g. Firefox's moz:name
    // and moz:scope on browsingContext.Info). ADR 17786 counts supported vendor extensions as part
    // of the spec, so they are declared fields: typed, and the shared type stays closed (#18184).
    // Where they go depends on direction, as for Ruby in #18190:
    //  - Received: optional fields on the shared type (Info gets mozName / mozScope), because
    //    responses and events arrive through the shared classes whatever the browser.
    //  - Sent (a command's params): a closed vendor-variant record (browsingContext
    //    .MozGetTreeParameters), sent only by the vendor variant of the module
    //    (BrowsingContext.Moz#getTree), so the shared params can never carry a vendor field.
    // An extensible type is left as is: it already keeps vendor fields as extensions.
    // An inline vendor enum is hoisted to a named type in the extended type's domain (moz:scope
    // becomes browsingContext.MozScope), since a field can only ref an enum; both directions share
    // it.
    @SuppressWarnings("unchecked")
    static Map<String, Object> foldVendorExtensions(Map<String, Object> schema) {
      Object vendor = schema.get("vendor");
      if (!(vendor instanceof Map)) return schema;
      Map<String, Object> types = new LinkedHashMap<>((Map<String, Object>) schema.get("types"));
      Map<String, Map<String, Object>> commandByParams = new LinkedHashMap<>();
      for (Map<String, Object> cmd :
          Optional.ofNullable((List<Map<String, Object>>) schema.get("commands"))
              .orElse(Collections.emptyList())) {
        Object params = cmd.get("params");
        if (params instanceof Map) {
          commandByParams.putIfAbsent(str((Map<String, Object>) params, "ref"), cmd);
        }
      }
      List<Map<String, Object>> vendorCommands = new ArrayList<>();
      for (Map.Entry<String, Object> ns : ((Map<String, Object>) vendor).entrySet()) {
        String namespace = ns.getKey();
        Map<String, Object> section = (Map<String, Object>) ns.getValue();
        Map<String, Object> extendsNode =
            Optional.ofNullable((Map<String, Object>) section.get("extends"))
                .orElse(Collections.emptyMap());
        for (Map.Entry<String, Object> ext : extendsNode.entrySet()) {
          String typeName = ext.getKey();
          Map<String, Object> type = (Map<String, Object>) types.get(typeName);
          if (type == null) {
            throw new IllegalStateException(
                "vendor " + namespace + " extends unknown type " + typeName);
          }
          if (!"record".equals(str(type, "kind"))) {
            throw new IllegalStateException(
                "vendor " + namespace + " extends " + typeName + ", which is not a record");
          }
          if (Boolean.TRUE.equals(type.get("extensible"))) continue;

          String domain =
              typeName.contains(".") ? typeName.substring(0, typeName.indexOf('.')) : "";
          Map<String, Object> command = commandByParams.get(typeName);
          List<Object> fields =
              new ArrayList<>(
                  Optional.ofNullable((List<Object>) type.get("fields"))
                      .orElse(Collections.emptyList()));
          Set<String> taken = new LinkedHashSet<>();
          Set<String> declaredWires = new LinkedHashSet<>();
          for (Object f : fields) {
            taken.add(str((Map<String, Object>) f, "name"));
            declaredWires.add(str((Map<String, Object>) f, "wire"));
          }

          Object vendorFields = ((Map<String, Object>) ext.getValue()).get("fields");
          if (!(vendorFields instanceof List)) {
            throw new IllegalStateException(
                "vendor " + namespace + " extends " + typeName + " without declaring any fields");
          }
          for (Object f : (List<Object>) vendorFields) {
            Map<String, Object> field = new LinkedHashMap<>((Map<String, Object>) f);
            String rawName = str(field, "name");
            String wire = str(field, "wire") != null ? str(field, "wire") : rawName;
            // A vendor may only add to a type; winning a clash would change the neutral protocol.
            if (declaredWires.contains(wire)) {
              throw new IllegalStateException(
                  "vendor " + namespace + " redeclares " + wire + " on " + typeName);
            }
            String prefixed = vendorFieldName(rawName);
            // A variant record is Firefox-only, so its fields drop the prefix (scope ->
            // "moz:scope") unless that clashes with a spec field; a shared type keeps it.
            String name = prefixed;
            if (command != null) {
              String stripped = vendorFieldName(stripNamespace(rawName, namespace));
              if (!taken.contains(stripped)) name = stripped;
            }
            field.put("name", name);
            field.put("wire", wire);
            field.put("required", Boolean.TRUE.equals(field.get("required")) && command != null);
            Map<String, Object> fieldType = (Map<String, Object>) field.get("type");
            if (fieldType != null && fieldType.get("enum") != null) {
              field.put("type", hoistVendorEnum(types, domain, prefixed, fieldType));
            }
            taken.add(name);
            fields.add(field);
          }

          Map<String, Object> folded = new LinkedHashMap<>(type);
          folded.put("fields", fields);
          if (command == null) {
            types.put(typeName, folded);
            continue;
          }
          String variantName =
              (domain.isEmpty() ? "" : domain + ".")
                  + capitalize(namespace)
                  + typeName.substring(typeName.indexOf('.') + 1);
          if (types.containsKey(variantName)) {
            throw new IllegalStateException(
                "vendor variant " + variantName + " conflicts with an existing type");
          }
          folded.remove("specHref");
          types.put(variantName, folded);
          Map<String, Object> variantCommand = new LinkedHashMap<>(command);
          Map<String, Object> paramsRef = new LinkedHashMap<>();
          paramsRef.put("ref", variantName);
          variantCommand.put("params", paramsRef);
          variantCommand.put("vendor", namespace);
          vendorCommands.add(variantCommand);
        }
        foldVendorCommands(schema, namespace, section, types, vendorCommands);
      }
      Map<String, Object> result = new LinkedHashMap<>(schema);
      result.put("types", types);
      result.put("vendorCommands", vendorCommands);
      return result;
    }

    // A vendor command in a spec domain (webExtension.moz:listExtensions) goes on that domain's
    // vendor variant, with the vendor types it reaches. A whole vendor domain (moz:debugging) has
    // no spec module to vary, so it isn't emitted; a vendor event in a spec domain is rejected
    // because a variant has no way to subscribe to it.
    private static void foldVendorCommands(
        Map<String, Object> schema,
        String namespace,
        Map<String, Object> section,
        Map<String, Object> types,
        List<Map<String, Object>> vendorCommands) {
      List<Map<String, Object>> specCommands = listOfMaps(schema, "commands");
      Set<String> specDomains = new LinkedHashSet<>();
      for (Map<String, Object> cmd : specCommands) specDomains.add(str(cmd, "domain"));
      for (Map<String, Object> evt : listOfMaps(schema, "events")) {
        specDomains.add(str(evt, "domain"));
      }

      for (Map<String, Object> evt : listOfMaps(section, "events")) {
        if (specDomains.contains(str(evt, "domain"))) {
          throw new IllegalStateException(
              "vendor event " + str(evt, "method") + " in a spec domain is unsupported");
        }
      }

      Map<String, Object> vendorTypes =
          Optional.ofNullable(mapField(section, "types")).orElse(Collections.emptyMap());
      for (Map<String, Object> cmd : listOfMaps(section, "commands")) {
        String domain = str(cmd, "domain");
        if (!specDomains.contains(domain)) continue;
        String name = stripNamespace(str(cmd, "name"), namespace);
        boolean shadowsSpec =
            specCommands.stream()
                .anyMatch(c -> domain.equals(str(c, "domain")) && name.equals(str(c, "name")));
        if (shadowsSpec) {
          throw new IllegalStateException(
              "vendor command " + str(cmd, "method") + " would shadow spec command " + name);
        }
        Map<String, Object> variantCommand = new LinkedHashMap<>(cmd);
        variantCommand.put("name", name);
        variantCommand.put("vendor", namespace);
        vendorCommands.add(variantCommand);
        collectVendorTypes(cmd.get("params"), vendorTypes, types);
        collectVendorTypes(cmd.get("result"), vendorTypes, types);
      }
    }

    @SuppressWarnings("unchecked")
    private static void collectVendorTypes(
        Object node, Map<String, Object> vendorTypes, Map<String, Object> into) {
      if (node instanceof List) {
        for (Object item : (List<Object>) node) collectVendorTypes(item, vendorTypes, into);
        return;
      }
      if (!(node instanceof Map)) return;
      Map<String, Object> map = (Map<String, Object>) node;
      String ref = str(map, "ref");
      if (ref != null && vendorTypes.containsKey(ref)) {
        Object vendorNode = vendorTypes.get(ref);
        Object existing = into.get(ref);
        if (existing == null) {
          into.put(ref, vendorNode);
          collectVendorTypes(vendorNode, vendorTypes, into);
        } else if (existing != vendorNode) {
          throw new IllegalStateException("vendor type " + ref + " collides with a spec type");
        }
      }
      for (Object value : map.values()) collectVendorTypes(value, vendorTypes, into);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listOfMaps(Map<String, Object> parent, String key) {
      Object list = parent.get(key);
      return list instanceof List ? (List<Map<String, Object>>) list : Collections.emptyList();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> hoistVendorEnum(
        Map<String, Object> types, String domain, String fieldName, Map<String, Object> fieldType) {
      String enumName = (domain.isEmpty() ? "" : domain + ".") + capitalize(fieldName);
      Map<String, Object> enumNode = new LinkedHashMap<>();
      enumNode.put("kind", "enum");
      enumNode.put("values", fieldType.get("enum"));
      enumNode.put("primitive", fieldType.getOrDefault("primitive", "string"));
      Object existing = types.get(enumName);
      if (existing != null && !existing.equals(enumNode)) {
        throw new IllegalStateException(
            "vendor enum " + enumName + " conflicts with an existing type");
      }
      types.put(enumName, enumNode);
      Map<String, Object> ref = new LinkedHashMap<>();
      if (fieldType.containsKey("nullable")) ref.put("nullable", fieldType.get("nullable"));
      ref.put("ref", enumName);
      return ref;
    }

    private static String stripNamespace(String name, String namespace) {
      String prefix = namespace + ":";
      return name.startsWith(prefix) ? name.substring(prefix.length()) : name;
    }

    // "moz:name" -> "mozName": the prefix stays so it can't collide with a spec field of the same
    // base name, and the colon (not a legal identifier character) camel-cases the next letter.
    private static String vendorFieldName(String name) {
      StringBuilder out = new StringBuilder();
      boolean upper = false;
      for (char c : name.toCharArray()) {
        if (c == ':' || c == '-' || c == '_') {
          upper = out.length() > 0;
        } else {
          out.append(upper ? Character.toUpperCase(c) : c);
          upper = false;
        }
      }
      return out.toString();
    }

    // The schema projector has no inline map form for a field, so a CDDL map such as
    // script.NodeProperties.attributes ({*text => text}) is hoisted into a synthetic record with
    // no fields and the value type under "map" (e.g. script.NodePropertiesAttributes). Resolving
    // that ref as a record would emit an empty nested class whose @WarnOnUnknownFields drops
    // every entry. Rewriting every ref to it into the inline map typeRef instead routes it through
    // the existing map handling in resolveJavaType, serializeExpr and immutableCopyExpr. This
    // runs over the whole schema, not just record fields, so that a ref nested in a list, map,
    // union, alias or command/event payload is inlined too — computeSyntheticChildren drops the
    // nested class for every such type, so any ref left behind would name a class that no longer
    // exists.
    @SuppressWarnings("unchecked")
    private static Object inlineSyntheticMaps(Object node, Map<String, Object> rawTypes) {
      if (node instanceof List) {
        return ((List<Object>) node)
            .stream().map(item -> inlineSyntheticMaps(item, rawTypes)).collect(Collectors.toList());
      }
      if (!(node instanceof Map)) return node;
      Map<String, Object> result = new LinkedHashMap<>();
      for (Map.Entry<String, Object> e : ((Map<String, Object>) node).entrySet()) {
        result.put(e.getKey(), inlineSyntheticMaps(e.getValue(), rawTypes));
      }
      String ref = str(result, "ref");
      Map<String, Object> value =
          ref == null || rawTypes == null ? null : syntheticMapValue(mapField(rawTypes, ref));
      if (value != null) {
        result.remove("ref");
        result.put("map", value);
      }
      return result;
    }

    // Returns the value typeRef of a field-less synthetic map record, or null if the node is not
    // one. Only primitive-valued maps are inlined for now, per the scope agreed in #18106. A ref-
    // or union-valued map is not: it still becomes an empty nested class that drops every entry
    // on receipt, a known gap until its value typing is decided. (The only such maps in the schema
    // today are Mozilla vendor types that nothing generated reaches: moz:firefoxOptions stays an
    // extension, and the moz:debugging domain isn't emitted.)
    @SuppressWarnings("unchecked")
    private static Map<String, Object> syntheticMapValue(Map<String, Object> node) {
      if (node == null) return null;
      if (!Boolean.TRUE.equals(node.get("synthetic"))) return null;
      if (!"record".equals(str(node, "kind"))) return null;
      List<Object> fields = (List<Object>) node.get("fields");
      if (fields != null && !fields.isEmpty()) return null;
      Object value = node.get("map");
      if (!(value instanceof Map)) return null;
      Map<String, Object> valueRef = (Map<String, Object>) value;
      return valueRef.containsKey("primitive") ? valueRef : null;
    }

    private static Map<String, List<Map<String, Object>>> groupByDomain(
        List<Map<String, Object>> entries) {
      Map<String, List<Map<String, Object>>> result = new LinkedHashMap<>();
      for (Map<String, Object> e : entries) {
        String domain = (String) e.get("domain");
        result.computeIfAbsent(domain, k -> new ArrayList<>()).add(e);
      }
      return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapField(Map<String, Object> parent, String key) {
      Object v = parent == null ? null : parent.get(key);
      return v instanceof Map ? (Map<String, Object>) v : null;
    }

    private static String str(Map<String, Object> map, String key) {
      Object v = map == null ? null : map.get(key);
      return v instanceof String ? (String) v : null;
    }
  }

  // ═══════════════════════════════════════════════════════════════
  // Static utilities (package-private for tests)
  // ═══════════════════════════════════════════════════════════════

  static String escapeReserved(String name) {
    return JAVA_RESERVED.contains(name) ? name + "_" : name;
  }

  static String domainPackage(String domain) {
    return BASE_PKG + ".protocol." + domain.toLowerCase(Locale.ROOT);
  }

  static String domainOf(String typeName) {
    int dot = typeName.indexOf('.');
    return dot >= 0 ? typeName.substring(0, dot) : typeName;
  }

  static String simpleNameOf(String typeName) {
    int dot = typeName.indexOf('.');
    return dot >= 0 ? typeName.substring(dot + 1) : typeName;
  }

  static String capitalize(String s) {
    if (s == null || s.isEmpty()) return s;
    return Character.toUpperCase(s.charAt(0)) + s.substring(1);
  }

  static String toConstantName(String camel) {
    // Insert underscore before each uppercase letter, then upper-case the whole string.
    // Locale.ROOT avoids locale-sensitive case conversion (e.g. Turkish "i" -> "İ") producing a
    // non-ASCII constant name depending on the JVM's default locale.
    return camel.replaceAll("([A-Z])", "_$1").toUpperCase(Locale.ROOT);
  }

  static String toEnumConstant(String wireValue) {
    String key =
        wireValue.toUpperCase(Locale.ROOT).replace('-', '_').replace('.', '_').replace(' ', '_');
    // A Java identifier can't start with a digit — a numeric enum value (e.g.
    // emulation.MediaFeaturesGrid's 0/1) would otherwise produce an invalid constant name.
    return !key.isEmpty() && Character.isDigit(key.charAt(0)) ? "_" + key : key;
  }

  static String primitiveToJava(String primitive, boolean box) {
    if (primitive == null) return "Object";
    switch (primitive) {
      case "string":
        return "String";
      case "integer":
        return box ? "Long" : "long";
      case "number":
        return "Number";
      case "boolean":
        return box ? "Boolean" : "boolean";
      case "any":
        return "Object";
      case "null":
        return "Void";
      default:
        return "Object";
    }
  }

  // ─── File I/O ─────────────────────────────────────────────────

  private static void writeFile(Path tempDir, String relativePath, String content)
      throws IOException {
    Path file = tempDir.resolve(relativePath);
    // getParent() is only ever null for a root path, which tempDir.resolve(relativePath) never
    // produces here (relativePath always has at least a package-derived directory component) —
    // requireNonNull makes that explicit instead of an unchecked call SpotBugs can't verify.
    Files.createDirectories(Objects.requireNonNull(file.getParent()));
    Files.write(file, content.getBytes(UTF_8));
  }

  // Files.walkFileTree does not guarantee a stable traversal order, and an unset JarEntry
  // timestamp defaults to the moment it's written — either would make bidi-generated.srcjar
  // differ byte-for-byte between builds of the exact same schema, which breaks Bazel's
  // action-cache reuse for everything downstream. Sorting entries by their normalized jar path
  // and zeroing every entry's timestamp makes the output a pure function of the generated
  // content.
  private static void packToJar(Path tempDir, Path outputJar) throws IOException {
    // Same reasoning as writeFile's requireNonNull: outputJar is always a bazel-supplied path
    // with a directory component, never a bare root.
    Files.createDirectories(Objects.requireNonNull(outputJar.getParent()));
    List<Path> paths;
    try (Stream<Path> walk = Files.walk(tempDir)) {
      paths =
          walk.filter(p -> !p.equals(tempDir))
              .sorted(Comparator.comparing(p -> relativeJarPath(tempDir, p)))
              .collect(Collectors.toList());
    }
    try (OutputStream os = Files.newOutputStream(outputJar);
        JarOutputStream jos = new JarOutputStream(os)) {
      for (Path path : paths) {
        boolean isDirectory = Files.isDirectory(path);
        String rel = relativeJarPath(tempDir, path);
        JarEntry entry = new JarEntry(isDirectory ? rel + "/" : rel);
        entry.setTime(0L);
        jos.putNextEntry(entry);
        if (!isDirectory) {
          try (InputStream is = Files.newInputStream(path)) {
            is.transferTo(jos);
          }
        }
        jos.closeEntry();
      }
    }
  }

  private static String relativeJarPath(Path root, Path path) {
    return root.relativize(path).toString().replace('\\', '/');
  }

  private static void deleteRecursive(Path dir) throws IOException {
    Files.walkFileTree(
        dir,
        new SimpleFileVisitor<Path>() {
          @Override
          public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
              throws IOException {
            Files.delete(file);
            return FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException {
            if (e != null) throw e;
            Files.delete(d);
            return FileVisitResult.CONTINUE;
          }
        });
  }

  // ─── Inner data class ─────────────────────────────────────────

  private static class FieldInfo {
    final String name;
    final String wire;
    final boolean required;
    final Map<String, Object> typeRef;

    FieldInfo(String name, String wire, boolean required, Map<String, Object> typeRef) {
      this.name = name;
      this.wire = wire;
      this.required = required;
      this.typeRef = typeRef;
    }
  }
}
