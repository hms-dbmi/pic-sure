package edu.harvard.hms.dbmi.avillach.conventions;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.tngtech.archunit.core.domain.JavaAnnotation;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaField;
import com.tngtech.archunit.core.domain.JavaGenericArrayType;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.domain.JavaParameter;
import com.tngtech.archunit.core.domain.JavaParameterizedType;
import com.tngtech.archunit.core.domain.JavaType;
import com.tngtech.archunit.core.domain.JavaTypeVariable;
import com.tngtech.archunit.core.domain.JavaWildcardType;

/**
 * The rules over request and response models, as pure functions over imported classes. A model with no
 * {@code @Schema} still reaches the served document, where its fields appear with a type and nothing that
 * says what they mean or what a real value looks like. A request member that carries HTML is sanitized as
 * the request is read.
 */
public final class SchemaRules {

    public static final String SCHEMA = "io.swagger.v3.oas.annotations.media.Schema";
    public static final String JSON_IGNORE = "com.fasterxml.jackson.annotation.JsonIgnore";
    public static final String JSON_SUB_TYPES = "com.fasterxml.jackson.annotation.JsonSubTypes";

    /** The shared model libraries whose classes the documented services bind and return. */
    public static final List<String> SHARED_MODEL_MODULES =
        List.of("libs/pic-sure-commons/pic-sure-api-model", "libs/pic-sure-commons/pic-sure-hpds-model");

    private static final List<String> FRAMEWORK_PACKAGES =
        List.of("java.", "javax.", "jdk.", "com.fasterxml.jackson.", "org.springframework.", "reactor.");

    private static final List<String> JDK_PACKAGES = List.of("java.", "javax.", "jdk.");

    private static final Set<String> NO_EXAMPLE =
        Set.of("boolean", "java.lang.Boolean", "java.lang.Object", "java.lang.Void", "java.util.Optional");

    private static final String OPTIONAL = "java.util.Optional";

    private static final String COLLECTION = "java.util.Collection";
    private static final Set<String> COLLECTIONS = Set.of(COLLECTION, "java.util.List", "java.util.Set");

    private static final String MAP = "java.util.Map";
    private static final Set<String> MAPS = Set.of(
        MAP, "java.util.HashMap", "java.util.LinkedHashMap", "java.util.TreeMap", "java.util.SortedMap", "java.util.NavigableMap",
        "java.util.concurrent.ConcurrentMap", "java.util.concurrent.ConcurrentHashMap"
    );

    /** The annotation that sanitizes an HTML request member, from {@code libs/pic-sure-spring-commons}. */
    public static final String SANITIZED_HTML = "edu.harvard.hms.dbmi.avillach.commons.html.SanitizedHtml";

    /** The advice that applies {@link #SANITIZED_HTML} to a {@code @RequestBody String} parameter. */
    public static final String SANITIZED_HTML_ADVICE = "edu.harvard.hms.dbmi.avillach.commons.html.SanitizedHtmlRequestBodyAdvice";

    private static final String IMPORT = "org.springframework.context.annotation.Import";
    private static final String SWAGGER_REQUEST_BODY = "io.swagger.v3.oas.annotations.parameters.RequestBody";
    private static final String STRING = "java.lang.String";
    private static final String TEXT_HTML = "text/html";
    private static final Pattern HTML_WORD = Pattern.compile("(?i)(?<![a-z])html(?![a-z])");

    private static final Set<JavaModifier> NOT_SERIALISED =Set.of(JavaModifier.STATIC, JavaModifier.SYNTHETIC, JavaModifier.TRANSIENT);

    private SchemaRules() {}

    /**
     * {@code schema-documented-models}: every model a documented handler binds or returns, and every model
     * reachable from one, is documented with {@code @Schema}.
     *
     * <p>The walk starts at each handler's {@code @RequestBody} parameter type and return type in the modules the
     * registry marks documented, hidden handlers included. From a type it follows generic arguments, array
     * component types, wildcard and type variable bounds, the superclass, the classes a {@code @JsonSubTypes}
     * names, and the type of every serialised field. It stops at primitives and at JDK, Jackson, Spring and
     * Reactor types, whose generic arguments are still followed. A class is looked up by name across the
     * documented modules and the shared model libraries, because a type another module compiled arrives in the
     * referring module as an unresolved stub with no fields and no annotations.
     *
     * <p>Every class reached carries a class-level {@code @Schema} with a non-blank description. Every
     * serialised field carries a {@code @Schema} with a non-blank description. The description and the example
     * are each read from whichever of the field and its accessors sets them, so a field can carry the example
     * while its getter carries the description. A record component's annotation is copied onto its field by the
     * compiler, so records are read the same way as classes. A field whose type is a value also carries a
     * non-blank example, and so does a collection, array or {@code Optional} of values at any depth. A value is
     * a primitive other than {@code boolean}, or a JDK class that is not exempt. The exempt types are
     * {@code Boolean}, {@code Object}, {@code Void}, enums and maps, and every type outside the JDK: nested
     * models, Jackson trees such as {@code JsonNode}, and type variables. Requiring the example of every JDK
     * class rather than of a fixed list means a {@code BigDecimal} or an {@code OffsetDateTime} cannot slip
     * through. An enum carries a description on the type and on each constant, and its other fields are not
     * read.
     *
     * <p>A field is not serialised, and so not checked or followed, when it is static, synthetic or transient,
     * or when it or its accessor carries {@code @JsonIgnore}. A field whose {@code @Schema}, on the field or on
     * an accessor, sets {@code hidden = true} is left out of the document, so it is neither checked nor
     * followed either.
     *
     * @param registry the parsed registry, which names the documented modules
     * @param modules module path mapped to that module's imported classes
     * @param sharedModelModules the module paths of the libraries that hold models the services share
     * @return one violation per missing description or example, per shared library that was not compiled, and
     *     per reached class that no checked module compiled
     */
    public static List<String> documentedModels(
        ModuleRegistry registry, Map<String, JavaClasses> modules, List<String> sharedModelModules
    ) {
        List<String> violations = new ArrayList<>();
        Map<String, JavaClasses> checked = compiled(registry.documentedModules(), modules);
        List<String> documented = List.copyOf(checked.keySet());
        checked.putAll(compiled(sharedModelModules, modules));
        for (String library : sharedModelModules) {
            if (!modules.containsKey(library)) {
                violations.add(library + " holds shared models but was not compiled (run make build)");
            }
        }
        Walk walk = new Walk(checked, new TreeSet<>(), violations);
        for (String module : documented) {
            for (JavaClass controller : Controllers.of(checked.get(module))) {
                for (JavaMethod handler : Controllers.handlerMethods(controller)) {
                    String from = SwaggerRules.at(module, controller, handler.getName());
                    for (JavaParameter parameter : handler.getParameters()) {
                        if (parameter.isAnnotatedWith(SignatureRules.REQUEST_BODY)) {
                            walk.follow(parameter.getType(), module, from, new TreeSet<>());
                        }
                    }
                    walk.follow(handler.getReturnType(), module, from, new TreeSet<>());
                }
            }
        }
        return violations;
    }

    /**
     * Picks the compiled modules out of a list of module paths, in the list's order.
     *
     * @param paths the module paths wanted
     * @param modules module path mapped to that module's imported classes, holding only the modules that compiled
     * @return each path in {@code paths} that {@code modules} holds, mapped to its classes; a path that did not compile is left out
     */
    private static Map<String, JavaClasses> compiled(Collection<String> paths, Map<String, JavaClasses> modules) {
        Map<String, JavaClasses> compiled = new LinkedHashMap<>();
        for (String path : paths) {
            if (modules.containsKey(path)) {
                compiled.put(path, modules.get(path));
            }
        }
        return compiled;
    }

    /**
     * One pass over the model graph.
     *
     * @param checked module path mapped to the classes of every module the rule reads
     * @param reached the names of the classes already visited, so each is checked once
     * @param violations the list every finding is added to
     */
    private record Walk(Map<String, JavaClasses> checked, Set<String> reached, List<String> violations) {

        private void follow(JavaType type, String module, String from, Set<String> variables) {
            if (type instanceof JavaParameterizedType parameterized) {
                follow(parameterized.toErasure(), module, from, variables);
                parameterized.getActualTypeArguments().forEach(argument -> follow(argument, module, from, variables));
            } else if (type instanceof JavaGenericArrayType array) {
                follow(array.getComponentType(), module, from, variables);
            } else if (type instanceof JavaWildcardType wildcard) {
                wildcard.getUpperBounds().forEach(bound -> follow(bound, module, from, variables));
                wildcard.getLowerBounds().forEach(bound -> follow(bound, module, from, variables));
            } else if (type instanceof JavaTypeVariable<?> variable) {
                if (variables.add(variable.getName())) {
                    variable.getUpperBounds().forEach(bound -> follow(bound, module, from, variables));
                }
            } else if (type instanceof JavaClass raw) {
                if (raw.isArray()) {
                    follow(raw.getComponentType(), module, from, variables);
                } else {
                    reach(raw.getName(), module, from);
                }
            }
        }

        private void reach(String name, String module, String from) {
            if (isFramework(name) || !reached.add(name)) {
                return;
            }
            Optional<String> owner = Stream.concat(Stream.of(module), checked.keySet().stream())
                .filter(candidate -> checked.get(candidate).contain(name))
                .findFirst();
            if (owner.isEmpty()) {
                violations.add(
                    from + " reaches " + name + ", which no documented module or shared model library compiles,"
                        + " so its @Schema cannot be read"
                );
                return;
            }
            check(owner.get(), checked.get(owner.get()).get(name));
        }

        private void check(String module, JavaClass model) {
            String at = SwaggerRules.at(module, model);
            if (text(Annotations.get(model, SCHEMA), "description").isEmpty()) {
                violations.add(at + " is missing a class-level @Schema description");
            }
            if (model.isEnum()) {
                for (JavaField constant : fields(model)) {
                    boolean isConstant = constant.getModifiers().contains(JavaModifier.ENUM);
                    if (isConstant && text(model, constant, "description").isEmpty()) {
                        violations.add(SwaggerRules.at(module, model, constant.getName()) + " is missing a @Schema description");
                    }
                }
                return;
            }
            List<JavaField> documented =
                fields(model).stream().filter(field -> isSerialised(model, field) && !isHidden(model, field)).toList();
            for (JavaField field : documented) {
                String where = SwaggerRules.at(module, model, field.getName());
                if (text(model, field, "description").isEmpty()) {
                    violations.add(where + " is missing a @Schema description");
                }
                if (needsExample(field.getType()) && text(model, field, "example").isEmpty()) {
                    violations.add(where + " is missing a @Schema example");
                }
            }
            model.getRawSuperclass().ifPresent(parent -> reach(parent.getName(), module, at));
            subtypes(model).forEach(subtype -> reach(subtype, module, at));
            for (JavaField field : documented) {
                follow(field.getType(), module, SwaggerRules.at(module, model, field.getName()), new TreeSet<>());
            }
        }
    }

    /**
     * {@code html-members-are-sanitized}: HTML that a documented handler accepts in a request body is sanitized as the request is read,
     * rather than stored as posted and left to the frontend to clean.
     *
     * <p>A {@code @RequestBody String} parameter carries HTML when its handler's effective {@code consumes} names {@code text/html}, or
     * when a swagger {@code @RequestBody} on it says HTML in its description. Any other {@code @RequestBody} type is walked the way
     * {@code schema-documented-models} walks it, through generic arguments, array components, superclasses, {@code @JsonSubTypes} and
     * the type of every serialised field, across the documented modules and the shared model libraries. A String field reached that way
     * carries HTML when its name contains {@code html} in any case, or when its {@code @Schema} description, on the field or an accessor,
     * says HTML as a word. A field hidden from the document is still read by Jackson, so it is checked too. Each such parameter and field
     * carries {@code @SanitizedHtml}. A record component's annotation reaches the field because {@code @SanitizedHtml} targets fields.
     *
     * <p>{@code @SanitizedHtml} on a field works through Jackson alone. On a String parameter it works only through
     * {@code SanitizedHtmlRequestBodyAdvice}, which lives outside every service's base package, so a module that puts it on a parameter
     * also lists that advice in an {@code @Import}.
     *
     * <p>The rule matches on names and descriptions, so an HTML field called {@code message} with no description that says HTML passes.
     *
     * @param registry the parsed registry, which names the documented modules
     * @param modules module path mapped to that module's imported classes
     * @param sharedModelModules the module paths of the libraries that hold models the services share
     * @return one violation per HTML parameter or field without {@code @SanitizedHtml}, and per module that sanitizes a parameter
     *     without importing the advice
     */
    public static List<String> htmlMembersAreSanitized(
        ModuleRegistry registry, Map<String, JavaClasses> modules, List<String> sharedModelModules
    ) {
        Map<String, JavaClasses> checked = compiled(registry.documentedModules(), modules);
        List<String> documented = List.copyOf(checked.keySet());
        checked.putAll(compiled(sharedModelModules, modules));
        List<String> violations = new ArrayList<>();
        HtmlWalk walk = new HtmlWalk(checked, new TreeSet<>(), violations);
        for (String module : documented) {
            boolean sanitizesAParameter = false;
            for (JavaClass controller : Controllers.of(checked.get(module))) {
                for (JavaMethod handler : Controllers.handlerMethods(controller)) {
                    for (JavaParameter parameter : handler.getParameters()) {
                        if (!parameter.isAnnotatedWith(SignatureRules.REQUEST_BODY)) {
                            continue;
                        }
                        if (!parameter.getRawType().getName().equals(STRING)) {
                            walk.follow(parameter.getType(), module, new TreeSet<>());
                        } else if (parameter.isAnnotatedWith(SANITIZED_HTML)) {
                            sanitizesAParameter = true;
                        } else if (takesHtml(controller, handler, parameter)) {
                            violations.add(
                                SwaggerRules.at(module, controller, handler.getName())
                                    + " takes an HTML @RequestBody String without @SanitizedHtml, so it is stored as posted"
                            );
                        }
                    }
                }
            }
            if (sanitizesAParameter && !importsAdvice(checked.get(module))) {
                violations.add(
                    module + " puts @SanitizedHtml on a @RequestBody String but no class lists SanitizedHtmlRequestBodyAdvice in an"
                        + " @Import, so the body is stored as posted"
                );
            }
        }
        return violations;
    }

    /**
     * One pass over the request model graph, looking for HTML String fields.
     *
     * @param checked module path mapped to the classes of every module the rule reads
     * @param reached the names of the classes already visited, so each is checked once
     * @param violations the list every finding is added to
     */
    private record HtmlWalk(Map<String, JavaClasses> checked, Set<String> reached, List<String> violations) {

        private void follow(JavaType type, String module, Set<String> variables) {
            if (type instanceof JavaParameterizedType parameterized) {
                follow(parameterized.toErasure(), module, variables);
                parameterized.getActualTypeArguments().forEach(argument -> follow(argument, module, variables));
            } else if (type instanceof JavaGenericArrayType array) {
                follow(array.getComponentType(), module, variables);
            } else if (type instanceof JavaWildcardType wildcard) {
                wildcard.getUpperBounds().forEach(bound -> follow(bound, module, variables));
                wildcard.getLowerBounds().forEach(bound -> follow(bound, module, variables));
            } else if (type instanceof JavaTypeVariable<?> variable) {
                if (variables.add(variable.getName())) {
                    variable.getUpperBounds().forEach(bound -> follow(bound, module, variables));
                }
            } else if (type instanceof JavaClass raw) {
                if (raw.isArray()) {
                    follow(raw.getComponentType(), module, variables);
                } else {
                    reach(raw.getName(), module);
                }
            }
        }

        private void reach(String name, String module) {
            if (isFramework(name) || !reached.add(name)) {
                return;
            }
            Stream.concat(Stream.of(module), checked.keySet().stream())
                .filter(candidate -> checked.get(candidate).contain(name))
                .findFirst()
                .ifPresent(owner -> check(owner, checked.get(owner).get(name)));
        }

        private void check(String module, JavaClass model) {
            if (model.isEnum()) {
                return;
            }
            List<JavaField> read = fields(model).stream().filter(field -> isSerialised(model, field)).toList();
            for (JavaField field : read) {
                if (carriesHtml(model, field) && !field.isAnnotatedWith(SANITIZED_HTML)) {
                    violations.add(
                        SwaggerRules.at(module, model, field.getName())
                            + " carries HTML from a request body without @SanitizedHtml, so it is stored as posted"
                    );
                }
            }
            model.getRawSuperclass().ifPresent(parent -> reach(parent.getName(), module));
            subtypes(model).forEach(subtype -> reach(subtype, module));
            for (JavaField field : read) {
                follow(field.getType(), module, new TreeSet<>());
            }
        }
    }

    private static boolean carriesHtml(JavaClass model, JavaField field) {
        if (!field.getRawType().getName().equals(STRING)) {
            return false;
        }
        return field.getName().toLowerCase(Locale.ROOT).contains("html") || text(model, field, "description").filter(SchemaRules::saysHtml)
            .isPresent();
    }

    private static boolean takesHtml(JavaClass controller, JavaMethod handler, JavaParameter parameter) {
        boolean documentedAsHtml = parameter.getAnnotations().stream()
            .filter(annotation -> annotation.getRawType().getName().equals(SWAGGER_REQUEST_BODY))
            .anyMatch(annotation -> Annotations.string(annotation, "description").filter(SchemaRules::saysHtml).isPresent());
        return documentedAsHtml || consumes(controller, handler).stream().anyMatch(type -> type.toLowerCase(Locale.ROOT).startsWith(TEXT_HTML));
    }

    private static List<String> consumes(JavaClass controller, JavaMethod handler) {
        List<String> own = Controllers.MAPPING_ANNOTATIONS.stream()
            .flatMap(name -> handler.getAnnotations().stream().filter(annotation -> annotation.getRawType().getName().equals(name)))
            .flatMap(annotation -> strings(annotation, "consumes").stream())
            .toList();
        if (!own.isEmpty()) {
            return own;
        }
        return controller.getAnnotations().stream()
            .filter(annotation -> annotation.getRawType().getName().equals(ContentTypeRules.REQUEST_MAPPING))
            .flatMap(annotation -> strings(annotation, "consumes").stream())
            .toList();
    }

    private static List<String> strings(JavaAnnotation<?> annotation, String property) {
        return annotation.getProperties().get(property) instanceof Object[] values
            ? Stream.of(values).map(String::valueOf).toList()
            : List.of();
    }

    private static boolean importsAdvice(JavaClasses classes) {
        return classes.stream()
            .flatMap(type -> type.getAnnotations().stream())
            .filter(annotation -> annotation.getRawType().getName().equals(IMPORT))
            .map(annotation -> annotation.getProperties().get("value"))
            .filter(Object[].class::isInstance)
            .flatMap(value -> Stream.of((Object[]) value))
            .anyMatch(imported -> imported instanceof JavaClass type && type.getName().equals(SANITIZED_HTML_ADVICE));
    }

    private static boolean saysHtml(String description) {
        return HTML_WORD.matcher(description).find();
    }

    private static boolean isFramework(String name) {
        return !name.contains(".") || FRAMEWORK_PACKAGES.stream().anyMatch(name::startsWith);
    }

    private static List<JavaField> fields(JavaClass model) {
        return model.getFields().stream().sorted(Comparator.comparing(JavaField::getName)).toList();
    }

    private static boolean isSerialised(JavaClass model, JavaField field) {
        if (field.getModifiers().stream().anyMatch(NOT_SERIALISED::contains) || field.isAnnotatedWith(JSON_IGNORE)) {
            return false;
        }
        return accessors(model, field).noneMatch(accessor -> accessor.isAnnotatedWith(JSON_IGNORE));
    }

    private static boolean isHidden(JavaClass model, JavaField field) {
        return schemas(model, field).anyMatch(schema -> Annotations.string(schema, "hidden").filter("true"::equals).isPresent());
    }

    private static Stream<JavaAnnotation<?>> schemas(JavaClass model, JavaField field) {
        Stream<JavaAnnotation<?>> onField = field.tryGetAnnotationOfType(SCHEMA).stream().map(annotation -> annotation);
        Stream<JavaAnnotation<?>> onAccessors = accessors(model, field)
            .flatMap(accessor -> accessor.tryGetAnnotationOfType(SCHEMA).stream())
            .map(annotation -> annotation);
        return Stream.concat(onField, onAccessors);
    }

    private static Stream<JavaMethod> accessors(JavaClass model, JavaField field) {
        String name = field.getName();
        String capitalised = name.substring(0, 1).toUpperCase() + name.substring(1);
        return Stream.of(name, "get" + capitalised, "is" + capitalised).flatMap(accessor -> model.tryGetMethod(accessor).stream());
    }

    private static List<String> subtypes(JavaClass model) {
        Object entries = Annotations.get(model, JSON_SUB_TYPES).map(annotation -> annotation.getProperties().get("value")).orElse(null);
        if (!(entries instanceof Object[] types)) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (Object type : types) {
            if (type instanceof JavaAnnotation<?> entry && entry.getProperties().get("value") instanceof JavaClass subtype) {
                names.add(subtype.getName());
            }
        }
        return names;
    }

    private static Optional<String> text(Optional<JavaAnnotation<?>> schema, String property) {
        return schema.flatMap(annotation -> Annotations.string(annotation, property)).filter(value -> !value.isBlank());
    }

    private static Optional<String> text(JavaClass model, JavaField field, String property) {
        return schemas(model, field)
            .flatMap(schema -> Annotations.string(schema, property).stream())
            .filter(value -> !value.isBlank())
            .findFirst();
    }

    private static boolean needsExample(JavaType type) {
        if (type instanceof JavaParameterizedType parameterized) {
            JavaClass raw = parameterized.toErasure();
            List<JavaType> arguments = parameterized.getActualTypeArguments();
            if (isCollection(raw) || raw.getName().equals(OPTIONAL)) {
                return arguments.size() == 1 && needsExample(arguments.get(0));
            }
            return needsExample(raw);
        }
        if (type instanceof JavaGenericArrayType array) {
            return needsExample(array.getComponentType());
        }
        if (type instanceof JavaClass raw) {
            return raw.isArray() ? needsExample(raw.getComponentType()) : isValue(raw);
        }
        return false;
    }

    private static boolean isValue(JavaClass type) {
        String name = type.getName();
        if (NO_EXAMPLE.contains(name) || type.isEnum() || isCollection(type) || isMap(type)) {
            return false;
        }
        return type.isPrimitive() || JDK_PACKAGES.stream().anyMatch(name::startsWith);
    }

    private static boolean isCollection(JavaClass type) {
        return COLLECTIONS.contains(type.getName()) || type.isAssignableTo(COLLECTION);
    }

    private static boolean isMap(JavaClass type) {
        return MAPS.contains(type.getName()) || type.isAssignableTo(MAP);
    }
}
