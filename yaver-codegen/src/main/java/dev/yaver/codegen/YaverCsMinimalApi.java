package dev.yaver.codegen;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.openapitools.codegen.CodegenConstants;
import org.openapitools.codegen.CodegenModel;
import org.openapitools.codegen.CodegenOperation;
import org.openapitools.codegen.CodegenParameter;
import org.openapitools.codegen.CodegenProperty;
import org.openapitools.codegen.CodegenResponse;
import org.openapitools.codegen.CodegenSecurity;
import org.openapitools.codegen.SupportingFile;
import org.openapitools.codegen.model.ApiInfoMap;
import org.openapitools.codegen.model.ModelMap;
import org.openapitools.codegen.model.ModelsMap;
import org.openapitools.codegen.model.OperationsMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * ASP.NET Core Minimal API server target for Native AOT hosts.
 *
 * <p>Models, naming, nullability and validation rules come from {@link YaverProxyCodegen}, so a
 * Minimal API host generated from a contract exposes the same wire shape as the FastEndpoints host
 * generated from it. What changes is the hosting surface:</p>
 * <ul>
 *   <li>models are plain {@code readonly struct}s with explicit JSON names (no FluentValidation);</li>
 *   <li>validation rules are emitted as plain C# that reports rule kind, property path and the
 *       contract's {@code x-message-*} text; the host renders the error response;</li>
 *   <li>one {@code JsonSerializerContext} covers every model and response type (STJ source generation);</li>
 *   <li>routes are {@code Map{Method}} calls the Request Delegate Generator can intercept; each operation
 *       is implemented by a handler interface;</li>
 *   <li>error responses are not constrained to ProblemDetails: there is no RPC bridge, the host produces
 *       the error body.</li>
 * </ul>
 * Unsupported contract features (form parameters, oneOf/anyOf models, additional properties, email and
 * credit card validators, array query parameters) fail generation instead of being dropped silently.
 */
public class YaverCsMinimalApi extends YaverProxyCodegen {
    private static final Logger LOGGER = LoggerFactory.getLogger(YaverCsMinimalApi.class);

    static final String RULES = "x-mapi-rules";
    static final String PATTERNS = "x-mapi-patterns";
    static final String TYPE = "x-mapi-type";
    static final String JSON_NAME = "x-mapi-json-name";

    private static final Set<String> VALUE_TYPES = Set.of(
            "bool", "byte", "sbyte", "short", "ushort", "int", "uint", "long", "ulong", "float", "double",
            "decimal", "char", "Guid", "DateTime", "DateTimeOffset", "DateOnly", "TimeOnly", "TimeSpan");

    private final Set<String> objectModels = new HashSet<>();
    private final Set<String> enumModels = new HashSet<>();
    // Contract schema name -> C# type name, for the context's schema lookup.
    private final Map<String, String> schemaTypes = new TreeMap<>();

    public YaverCsMinimalApi() {
        super();
        modelTemplateFiles.clear();
        apiTemplateFiles.clear();
        modelDocTemplateFiles.clear();
        apiDocTemplateFiles.clear();
        modelTestTemplateFiles.clear();
        apiTestTemplateFiles.clear();
        modelTemplateFiles.put("model.mustache", ".cs");
        apiTemplateFiles.put("endpoints.mustache", "Endpoints.cs");
        embeddedTemplateDir = templateDir = "yaver-cs-minimal-api";
    }

    @Override
    public String getName() {
        return "yaver-cs-minimal-api";
    }

    @Override
    public String getHelp() {
        return "Generates ASP.NET Core Minimal API endpoints, models, validators and a System.Text.Json "
                + "source generation context for Native AOT hosts.";
    }

    @Override
    public void processOpts() {
        super.processOpts();
        supportingFiles.clear();

        String folder = sourceFolder + File.separator + packageName;
        String api = (String) additionalProperties.getOrDefault(CodegenConstants.API_NAME, apiName);
        supportingFiles.add(new SupportingFile("json-context.mustache", folder, api + "JsonContext.cs"));
        supportingFiles.add(new SupportingFile("route-builder.mustache", folder, api + "Endpoints.cs"));
        supportingFiles.add(new SupportingFile("operations.mustache", folder, api + "Operations.cs"));
        supportingFiles.add(new SupportingFile("runtime.mustache", folder, api + "Runtime.cs"));
        supportingFiles.add(new SupportingFile("unimplemented.mustache", folder, api + "UnimplementedHandlers.cs"));
    }

    /** No RPC bridge: only the single concrete 2xx success response is required. */
    @Override
    protected CodegenResponse resolveSuccessResponse(CodegenOperation op, List<ModelMap> allModels) {
        return ResponseContractValidator.requireSingleSuccessResponse(op, allModels);
    }

    @Override
    public Map<String, ModelsMap> postProcessAllModels(Map<String, ModelsMap> objs) {
        Map<String, ModelsMap> result = super.postProcessAllModels(objs);

        for (ModelsMap models : result.values()) {
            for (ModelMap modelMap : models.getModels()) {
                CodegenModel model = modelMap.getModel();
                (model.isEnum ? enumModels : objectModels).add(model.classname);
                schemaTypes.put(model.name, model.classname);
            }
        }

        for (ModelsMap models : result.values()) {
            for (ModelMap modelMap : models.getModels()) {
                CodegenModel model = modelMap.getModel();
                if (!model.isEnum) {
                    prepareObjectModel(model);
                }
            }
        }

        return result;
    }

    private void prepareObjectModel(CodegenModel model) {
        if ((model.oneOf != null && !model.oneOf.isEmpty()) || (model.anyOf != null && !model.anyOf.isEmpty())) {
            throw unsupported(model.classname, "oneOf/anyOf models");
        }
        if (model.isAdditionalPropertiesTrue) {
            throw unsupported(model.classname, "additionalProperties");
        }

        List<String> rules = new ArrayList<>();
        List<Map<String, String>> patterns = new ArrayList<>();

        for (CodegenProperty property : model.vars) {
            if (property.items != null && property.items.isEnum && property.items.complexType == null) {
                throw unsupported(model.classname + "." + property.name, "arrays of inline enums");
            }
            String declared = declaredType(property);
            property.vendorExtensions.put(TYPE, declared);
            property.vendorExtensions.put("x-mapi-inner-enum",
                    property.isEnum && property.complexType == null && !property.isContainer);

            String jsonName = camelCaseLikeSystemTextJson(property.name);
            property.vendorExtensions.put(JSON_NAME, jsonName);
            if (!jsonName.equals(property.baseName)) {
                LOGGER.warn("{}.{}: the contract names the property '{}' but the FastEndpoints host writes '{}' "
                        + "(camelCase of the C# name); the Minimal API host writes '{}' as well.",
                        model.classname, property.name, property.baseName, jsonName, jsonName);
            }

            addRules(model.classname, property, rules, patterns);
        }

        model.vendorExtensions.put(RULES, rules);
        model.vendorExtensions.put(PATTERNS, patterns);
        model.vendorExtensions.put("x-mapi-has-patterns", !patterns.isEmpty());
    }

    /** The C# type exactly as YaverProxyCodegen's modelGeneric template declares it. */
    private static String declaredType(CodegenProperty property) {
        if (property.isEnum) {
            String type = property.complexType != null ? property.complexType : property.datatypeWithEnum;
            return type + (!property.isContainer && !property.required ? "?" : "");
        }
        return property.dataType + (!property.required ? "?" : "");
    }

    private enum Kind { STRING, COLLECTION, REFERENCE, VALUE, ENUM, STRUCT }

    private Kind kindOf(String owner, CodegenProperty property) {
        String type = property.isEnum && property.complexType != null ? property.complexType
                : property.isEnum ? property.datatypeWithEnum : property.dataType;
        if (property.isEnum || enumModels.contains(type)) {
            return Kind.ENUM;
        }
        if (property.isContainer || property.isArray || property.isMap) {
            return Kind.COLLECTION;
        }
        if ("string".equals(type)) {
            return Kind.STRING;
        }
        if (VALUE_TYPES.contains(type)) {
            return Kind.VALUE;
        }
        if (objectModels.contains(type)) {
            return Kind.STRUCT;
        }
        if ("Object".equals(type) || "object".equals(type) || "byte[]".equals(type)
                || "System.IO.Stream".equals(type)) {
            return Kind.REFERENCE;
        }
        throw unsupported(owner + "." + property.name, "property type '" + type + "'");
    }

    /**
     * Mirrors YaverProxyCodegen's validatable.mustache rule by rule and in the same order, with
     * FluentValidation's semantics: null passes every rule except NotNull/NotEmpty, NotEmpty rejects
     * whitespace strings, empty collections and default values.
     */
    private void addRules(String owner, CodegenProperty p, List<String> rules, List<Map<String, String>> patterns) {
        String name = p.name;
        Kind kind = kindOf(owner, p);
        boolean nullable = !p.required || kind == Kind.STRING || kind == Kind.COLLECTION || kind == Kind.REFERENCE;
        String required = message(p, "x-message-required");

        if (p.required) {
            if (nullable) {
                rules.add(rule(name + " is null", name, "NotNull", required, null));
            }
            if (p.isString) {
                rules.add(rule(notEmptyCondition(owner, p, kind), name, "NotEmpty", required, null));
            }
            if (p.isArray) {
                rules.add(rule(name + " is null || " + name + ".Count == 0", name, "NotEmpty", required, null));
            }
        }

        if (p.isEnum) {
            String condition = p.required && !p.isContainer
                    ? "!global::System.Enum.IsDefined(" + name + ")"
                    : name + " is { } __" + name + " && !global::System.Enum.IsDefined(__" + name + ")";
            if (p.isContainer) {
                throw unsupported(owner + "." + name, "enum collections");
            }
            rules.add(rule(condition, name, "IsInEnum", message(p, "x-message-enum"), null));
            return;
        }

        if (p.maxLength != null) {
            requireString(owner, p, kind, "maxLength");
            rules.add(rule(name + " is { Length: > " + p.maxLength + " }", name, "MaximumLength",
                    message(p, "x-message-maxLength"), String.valueOf(p.maxLength)));
        }
        if (p.minLength != null) {
            requireString(owner, p, kind, "minLength");
            rules.add(rule(name + " is { Length: < " + p.minLength + " }", name, "MinimumLength",
                    message(p, "x-message-minLength"), String.valueOf(p.minLength)));
        }
        if (p.maximum != null) {
            rules.add(rule(name + " > " + numericLiteral(p, p.maximum), name, "LessThanOrEqualTo",
                    message(p, "x-message-maximum"), p.maximum));
        }
        if (p.minimum != null) {
            rules.add(rule(name + " < " + numericLiteral(p, p.minimum), name, "GreaterThanOrEqualTo",
                    message(p, "x-message-minimum"), p.minimum));
        }
        if (p.pattern != null) {
            requireString(owner, p, kind, "pattern");
            String method = name + "Pattern";
            Map<String, String> pattern = new LinkedHashMap<>();
            pattern.put("method", method);
            pattern.put("pattern", verbatim(p.pattern));
            patterns.add(pattern);
            rules.add(rule(name + " is { } __" + name + " && !" + method + "().IsMatch(__" + name + ")", name,
                    "Matches", message(p, "x-message-pattern"), p.pattern));
        }
        if (p.vendorExtensions.containsKey("x-validator-email")) {
            throw unsupported(owner + "." + name, "x-validator-email");
        }
        if (p.vendorExtensions.containsKey("x-validator-creditcard")) {
            throw unsupported(owner + "." + name, "x-validator-creditcard");
        }
    }

    private String notEmptyCondition(String owner, CodegenProperty p, Kind kind) {
        switch (kind) {
            case STRING:
                return "string.IsNullOrWhiteSpace(" + p.name + ")";
            case COLLECTION:
                return p.name + " is null || " + p.name + ".Count == 0";
            case VALUE:
            case ENUM:
                return p.name + " == default";
            default:
                throw unsupported(owner + "." + p.name, "NotEmpty on " + kind.name().toLowerCase(Locale.ROOT));
        }
    }

    private static void requireString(String owner, CodegenProperty p, Kind kind, String constraint) {
        if (kind != Kind.STRING) {
            throw unsupported(owner + "." + p.name, constraint + " on a non-string property");
        }
    }

    private static String numericLiteral(CodegenProperty p, String value) {
        return "decimal".equals(p.dataType) ? value + "m" : value;
    }

    private static String rule(String condition, String name, String rule, String message, String argument) {
        return "if (" + condition + ") result.Add(prefix, \"" + name + "\", ValidationRule." + rule + ", "
                + (message == null ? "null" : literal(message)) + ", "
                + (argument == null ? "null" : literal(argument)) + ");";
    }

    private static String message(CodegenProperty p, String extension) {
        Object value = p.vendorExtensions.get(extension);
        return value == null ? null : value.toString();
    }

    @Override
    public OperationsMap postProcessOperationsWithModels(OperationsMap objs, List<ModelMap> allModels) {
        OperationsMap result = super.postProcessOperationsWithModels(objs, allModels);

        for (CodegenOperation op : result.getOperations().getOperation()) {
            if (!op.formParams.isEmpty()) {
                throw unsupported(op.operationId, "form parameters");
            }

            op.vendorExtensions.put("x-mapi-map-method", "Map" + op.httpMethod);
            op.vendorExtensions.put("x-mapi-name", literal(contractOperationId(op)));
            op.vendorExtensions.put("x-mapi-handler", "I" + op.operationIdCamelCase + "Handler");

            boolean bodyless = Boolean.TRUE.equals(op.vendorExtensions.get("successResponseBodyless"));
            if (!bodyless) {
                String responseType = (String) op.vendorExtensions.get("successResponseModel");
                op.vendorExtensions.put("x-mapi-response-type", responseType);
                op.vendorExtensions.put("x-mapi-response-type-info", typeInfoName(responseType));
            }

            // One list in binding order (route, header, query, body) for the [AsParameters] request record.
            List<CodegenParameter> requestParams = new ArrayList<>();
            for (CodegenParameter parameter : op.pathParams) {
                requestParams.add(bind(parameter, "FromRoute(Name = " + literal(parameter.baseName) + ")", false));
            }
            for (CodegenParameter parameter : op.headerParams) {
                requestParams.add(bind(parameter, "FromHeader(Name = " + literal(parameter.baseName) + ")", false));
            }
            for (CodegenParameter parameter : op.queryParams) {
                if (parameter.isContainer) {
                    throw unsupported(op.operationId + "." + parameter.baseName, "array query parameters");
                }
                requestParams.add(bind(parameter, "FromQuery(Name = " + literal(parameter.baseName) + ")", true));
            }
            if (op.bodyParam != null) {
                requestParams.add(bind(op.bodyParam, "FromBody", false));
                op.vendorExtensions.put("x-mapi-validate-body", objectModels.contains(op.bodyParam.dataType));
            }
            op.vendorExtensions.put("x-mapi-request-params", requestParams);
            op.vendorExtensions.put("x-mapi-http-method", op.httpMethod.toUpperCase(Locale.ROOT));

            List<String> roles = new ArrayList<>();
            if (op.authMethods != null) {
                for (CodegenSecurity security : op.authMethods) {
                    if (security.scopes != null) {
                        for (Map<String, Object> scope : security.scopes) {
                            roles.add(literal(String.valueOf(scope.get("scope"))));
                        }
                    }
                }
            }
            op.vendorExtensions.put("x-mapi-anonymous", !op.hasAuthMethods);
            op.vendorExtensions.put("x-mapi-roles", String.join(", ", roles));
            op.vendorExtensions.put("x-mapi-has-roles", !roles.isEmpty());
        }

        return result;
    }

    /**
     * Path and header parameters keep the FastEndpoints host's types (a missing header is rejected);
     * query parameters are optional there, so they bind as nullable here.
     */
    private static CodegenParameter bind(CodegenParameter parameter, String attribute, boolean optional) {
        String type = parameter.dataType;
        if (optional && !type.endsWith("?")) {
            type += "?";
        }
        parameter.vendorExtensions.put("x-mapi-attribute", attribute);
        parameter.vendorExtensions.put(TYPE, type);
        return parameter;
    }

    @Override
    public Map<String, Object> postProcessSupportingFileData(Map<String, Object> objs) {
        Map<String, String> jsonTypes = new TreeMap<>();
        for (String model : objectModels) {
            jsonTypes.put(model, typeInfoName(model));
        }
        for (String model : enumModels) {
            jsonTypes.put(model, typeInfoName(model));
        }

        List<Map<String, Object>> apis = new ArrayList<>();
        List<Map<String, Object>> operations = new ArrayList<>();
        ApiInfoMap apiInfo = (ApiInfoMap) objs.get("apiInfo");
        for (OperationsMap api : apiInfo.getApis()) {
            Map<String, Object> apiEntry = new LinkedHashMap<>();
            apiEntry.put("baseName", api.get("baseName"));
            apis.add(apiEntry);

            for (CodegenOperation op : api.getOperations().getOperation()) {
                Object responseType = op.vendorExtensions.get("x-mapi-response-type");
                if (responseType != null) {
                    jsonTypes.put((String) responseType, typeInfoName((String) responseType));
                }
                if (op.bodyParam != null) {
                    jsonTypes.put(op.bodyParam.dataType, typeInfoName(op.bodyParam.dataType));
                }

                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("operationId", literal(contractOperationId(op)));
                entry.put("httpMethod", op.httpMethod.toUpperCase(Locale.ROOT));
                entry.put("path", literal(op.path));
                entry.put("bodySchema", op.bodyParam == null ? "null" : literal(schemaName(op.bodyParam.dataType)));
                entry.put("roles", op.vendorExtensions.get("x-mapi-roles"));
                entry.put("allowAnonymous", op.vendorExtensions.get("x-mapi-anonymous"));
                entry.put("successStatusCode", op.vendorExtensions.get("successResponseCode"));
                entry.put("tag", api.get("baseName"));
                entry.put("handler", op.vendorExtensions.get("x-mapi-handler"));
                entry.put("operationIdCamelCase", op.operationIdCamelCase);
                entry.put("hasParams", op.getHasParams());
                entry.put("responseType", responseType);
                entry.put("bodyless", responseType == null);
                operations.add(entry);
            }
        }

        List<Map<String, String>> types = new ArrayList<>();
        jsonTypes.forEach((type, propertyName) -> {
            Map<String, String> entry = new LinkedHashMap<>();
            entry.put("type", type);
            entry.put("propertyName", propertyName);
            types.add(entry);
        });

        List<Map<String, String>> schemas = new ArrayList<>();
        schemaTypes.forEach((schema, type) -> {
            Map<String, String> entry = new LinkedHashMap<>();
            entry.put("schema", literal(schema));
            entry.put("propertyName", jsonTypes.get(type));
            schemas.add(entry);
        });

        objs.put("x-mapi-json-types", types);
        objs.put("x-mapi-schemas", schemas);
        objs.put("x-mapi-apis", apis);
        objs.put("x-mapi-operations", operations);
        return objs;
    }

    /** Deterministic JsonTypeInfo property name: List&lt;Item&gt; becomes ListItem. */
    static String typeInfoName(String type) {
        return type.replaceAll("[^A-Za-z0-9]", "");
    }

    /** Port of System.Text.Json's JsonCamelCaseNamingPolicy (what the FastEndpoints host writes). */
    static String camelCaseLikeSystemTextJson(String name) {
        if (name == null || name.isEmpty() || !Character.isUpperCase(name.charAt(0))) {
            return name;
        }
        char[] chars = name.toCharArray();
        for (int i = 0; i < chars.length; i++) {
            if (i == 1 && !Character.isUpperCase(chars[i])) {
                break;
            }
            boolean hasNext = i + 1 < chars.length;
            if (i > 0 && hasNext && !Character.isUpperCase(chars[i + 1])) {
                if (chars[i + 1] == ' ') {
                    chars[i] = Character.toLowerCase(chars[i]);
                }
                break;
            }
            chars[i] = Character.toLowerCase(chars[i]);
        }
        return new String(chars);
    }

    /** The operationId as written in the contract (endpoint name, operation list). */
    private static String contractOperationId(CodegenOperation op) {
        return op.operationIdOriginal != null ? op.operationIdOriginal : op.operationId;
    }

    /** Contract schema name of a generated type; the type name itself when it is not a component schema. */
    private String schemaName(String type) {
        for (Map.Entry<String, String> entry : schemaTypes.entrySet()) {
            if (entry.getValue().equals(type)) {
                return entry.getKey();
            }
        }
        return type;
    }

    static String literal(String value) {
        StringBuilder builder = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            switch (c) {
                case '"': builder.append("\\\""); break;
                case '\\': builder.append("\\\\"); break;
                case '\n': builder.append("\\n"); break;
                case '\r': builder.append("\\r"); break;
                case '\t': builder.append("\\t"); break;
                default: builder.append(c);
            }
        }
        return builder.append('"').toString();
    }

    private static String verbatim(String value) {
        return "@\"" + value.replace("\"", "\"\"") + "\"";
    }

    private static IllegalArgumentException unsupported(String where, String what) {
        return new IllegalArgumentException("yaver-cs-minimal-api: " + where + " uses " + what
                + ", which this generator does not support yet.");
    }
}
