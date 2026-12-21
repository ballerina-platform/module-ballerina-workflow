/*
 * Copyright (c) 2026, WSO2 LLC. (https://www.wso2.com).
 *
 * WSO2 LLC. licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.ballerina.lib.workflow.compiler;

import io.ballerina.compiler.api.SemanticModel;
import io.ballerina.compiler.api.symbols.Annotatable;
import io.ballerina.compiler.api.symbols.AnnotationAttachmentSymbol;
import io.ballerina.compiler.api.symbols.AnnotationSymbol;
import io.ballerina.compiler.api.symbols.FunctionSymbol;
import io.ballerina.compiler.api.symbols.ModuleSymbol;
import io.ballerina.compiler.api.symbols.ObjectTypeSymbol;
import io.ballerina.compiler.api.symbols.ParameterKind;
import io.ballerina.compiler.api.symbols.ParameterSymbol;
import io.ballerina.compiler.api.symbols.Qualifiable;
import io.ballerina.compiler.api.symbols.Qualifier;
import io.ballerina.compiler.api.symbols.RecordFieldSymbol;
import io.ballerina.compiler.api.symbols.RecordTypeSymbol;
import io.ballerina.compiler.api.symbols.Symbol;
import io.ballerina.compiler.api.symbols.SymbolKind;
import io.ballerina.compiler.api.symbols.TypeDefinitionSymbol;
import io.ballerina.compiler.api.symbols.TypeDescKind;
import io.ballerina.compiler.api.symbols.TypeReferenceTypeSymbol;
import io.ballerina.compiler.api.symbols.TypeSymbol;
import io.ballerina.compiler.api.symbols.UnionTypeSymbol;
import io.ballerina.compiler.api.symbols.VariableSymbol;
import io.ballerina.compiler.api.values.ConstantValue;
import io.ballerina.compiler.syntax.tree.AnnotationNode;
import io.ballerina.compiler.syntax.tree.ExpressionNode;
import io.ballerina.compiler.syntax.tree.FunctionArgumentNode;
import io.ballerina.compiler.syntax.tree.FunctionDefinitionNode;
import io.ballerina.compiler.syntax.tree.IntersectionTypeDescriptorNode;
import io.ballerina.compiler.syntax.tree.MetadataNode;
import io.ballerina.compiler.syntax.tree.ModulePartNode;
import io.ballerina.compiler.syntax.tree.Node;
import io.ballerina.compiler.syntax.tree.NodeList;
import io.ballerina.compiler.syntax.tree.OptionalTypeDescriptorNode;
import io.ballerina.compiler.syntax.tree.ParameterizedTypeDescriptorNode;
import io.ballerina.compiler.syntax.tree.ParenthesisedTypeDescriptorNode;
import io.ballerina.compiler.syntax.tree.QualifiedNameReferenceNode;
import io.ballerina.compiler.syntax.tree.RecordFieldNode;
import io.ballerina.compiler.syntax.tree.RemoteMethodCallActionNode;
import io.ballerina.compiler.syntax.tree.SeparatedNodeList;
import io.ballerina.compiler.syntax.tree.SimpleNameReferenceNode;
import io.ballerina.compiler.syntax.tree.SyntaxKind;
import io.ballerina.compiler.syntax.tree.TypeDefinitionNode;
import io.ballerina.compiler.syntax.tree.UnionTypeDescriptorNode;
import io.ballerina.projects.Document;
import io.ballerina.projects.DocumentId;
import io.ballerina.projects.Module;
import io.ballerina.projects.Package;
import io.ballerina.projects.PackageCompilation;
import io.ballerina.tools.diagnostics.Location;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Utility methods shared across workflow compiler plugin components.
 *
 * @since 0.1.0
 */
public final class WorkflowPluginUtils {

    // How many type definitions an event's future type is followed through, as in `type A B; type B future<T>;`.
    private static final int MAX_TYPE_DEFINITION_HOPS = 8;

    private WorkflowPluginUtils() {
        // Private constructor to prevent instantiation
    }

    /**
     * Checks if a module is the ballerina/workflow module.
     *
     * @param moduleSymbol the module symbol to check
     * @return true if it's the workflow module, false otherwise
     */
    public static boolean isWorkflowModule(ModuleSymbol moduleSymbol) {
        if (moduleSymbol == null) {
            return false;
        }
        Optional<String> moduleNameOpt = moduleSymbol.getName();
        if (moduleNameOpt.isEmpty() || !WorkflowConstants.PACKAGE_NAME.equals(moduleNameOpt.get())) {
            return false;
        }
        String orgName = moduleSymbol.id().orgName();
        return WorkflowConstants.PACKAGE_ORG.equals(orgName);
    }

    /** The module that defines the language's {@code @display} annotation. */
    private static final String LANG_ANNOTATIONS_MODULE = "lang.annotations";
    private static final String DISPLAY_ANNOTATION = "display";
    private static final String DISPLAY_LABEL_FIELD = "label";
    private static final String DISPLAY_ICON_FIELD = "iconPath";

    /**
     * What a {@code @display} annotation says about a declaration: its human-readable label and
     * an optional icon. Neither is an identity — a rename here changes nothing the engine keys on.
     *
     * @param label    the label, or {@code null} when the annotation is absent or has none
     * @param iconPath the icon path, or {@code null}
     */
    public record DisplayInfo(String label, String iconPath) {
        public static final DisplayInfo NONE = new DisplayInfo(null, null);
    }

    /**
     * Reads the language's {@code @display} annotation from a function or variable symbol. The
     * annotation is source-only, so its value is a compile-time constant the semantic model
     * already holds; blank labels are reported as absent.
     *
     * @param symbol the annotated symbol
     * @return the display info, never {@code null}
     */
    public static DisplayInfo displayOf(Symbol symbol) {
        Map<String, Object> fields = displayFieldsOf(symbol);
        if (fields == null) {
            return DisplayInfo.NONE;
        }
        String label = blankToNull(fields.get(DISPLAY_LABEL_FIELD));
        String icon = blankToNull(fields.get(DISPLAY_ICON_FIELD));
        return label == null && icon == null ? DisplayInfo.NONE : new DisplayInfo(label, icon);
    }

    // The @display annotation's constant fields on a symbol, or null when it carries none
    private static Map<String, Object> displayFieldsOf(Symbol symbol) {
        if (!(symbol instanceof Annotatable annotatable)) {
            return null;
        }
        for (AnnotationAttachmentSymbol attachment : annotatable.annotAttachments()) {
            if (isDisplayAnnotation(attachment.typeDescriptor())) {
                return constantMappingOf(attachment.attachmentValue().map(ConstantValue::value).orElse(null));
            }
        }
        return null;
    }

    /**
     * Whether the declaration carries a {@code @display} whose {@code label} evaluates to a blank string —
     * judged from the constant value, so {@code "\t"} and a reference to a blank constant both count.
     *
     * @param symbol the annotated symbol
     * @return true when a label is given and blank
     */
    public static boolean hasBlankDisplayLabel(Symbol symbol) {
        Map<String, Object> fields = displayFieldsOf(symbol);
        return fields != null && fields.containsKey(DISPLAY_LABEL_FIELD)
                && blankToNull(fields.get(DISPLAY_LABEL_FIELD)) == null;
    }

    /**
     * Whether the annotation is the language's {@code @display}.
     *
     * @param annotation the annotation symbol
     * @return true for {@code ballerina/lang.annotations:display}
     */
    public static boolean isDisplayAnnotation(AnnotationSymbol annotation) {
        if (!annotation.getName().map(DISPLAY_ANNOTATION::equals).orElse(false)) {
            return false;
        }
        Optional<ModuleSymbol> module = annotation.getModule();
        return module.isPresent() && WorkflowConstants.PACKAGE_ORG.equals(module.get().id().orgName())
                && LANG_ANNOTATIONS_MODULE.equals(module.get().id().moduleName());
    }

    // A constant mapping value's fields, with nested ConstantValue wrappers unwrapped.
    private static Map<String, Object> constantMappingOf(Object value) {
        Map<String, Object> fields = new java.util.HashMap<>();
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                Object fieldValue = entry.getValue() instanceof ConstantValue constant ? constant.value()
                        : entry.getValue();
                fields.put(String.valueOf(entry.getKey()), fieldValue);
            }
        }
        return fields;
    }

    private static String blankToNull(Object value) {
        return value instanceof String text && !text.isBlank() ? text : null;
    }

    /**
     * Checks if a function has a specific workflow annotation.
     *
     * @param functionNode   the function definition node
     * @param semanticModel  the semantic model
     * @param annotationName the annotation name to check for
     * @return true if the function has the specified annotation
     */
    public static boolean hasWorkflowAnnotation(FunctionDefinitionNode functionNode, 
                                                 SemanticModel semanticModel,
                                                 String annotationName) {
        Optional<MetadataNode> metadataOpt = functionNode.metadata();
        if (metadataOpt.isEmpty()) {
            return false;
        }

        NodeList<AnnotationNode> annotations = metadataOpt.get().annotations();
        for (AnnotationNode annotation : annotations) {
            if (isWorkflowAnnotation(annotation, semanticModel, annotationName)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks if an annotation is a specific workflow annotation.
     *
     * @param annotation     the annotation node
     * @param semanticModel  the semantic model
     * @param expectedName   the expected annotation name
     * @return true if it's the specified workflow annotation
     */
    public static boolean isWorkflowAnnotation(AnnotationNode annotation, SemanticModel semanticModel,
                                                String expectedName) {
        Optional<Symbol> symbolOpt = semanticModel.symbol(annotation);
        if (symbolOpt.isEmpty()) {
            return false;
        }

        Symbol symbol = symbolOpt.get();
        if (symbol.kind() != SymbolKind.ANNOTATION) {
            return false;
        }

        AnnotationSymbol annotationSymbol = (AnnotationSymbol) symbol;
        Optional<String> nameOpt = annotationSymbol.getName();
        if (nameOpt.isEmpty() || !expectedName.equals(nameOpt.get())) {
            return false;
        }

        Optional<ModuleSymbol> moduleOpt = annotationSymbol.getModule();
        return moduleOpt.isPresent() && isWorkflowModule(moduleOpt.get());
    }

    /**
     * Checks if a function symbol has a specific workflow annotation.
     *
     * @param functionSymbol the function symbol
     * @param annotationName the annotation name to check for
     * @return true if the function has the specified annotation
     */
    public static boolean hasWorkflowAnnotation(FunctionSymbol functionSymbol, String annotationName) {
        List<AnnotationSymbol> annotations = functionSymbol.annotations();
        for (AnnotationSymbol annotation : annotations) {
            Optional<String> nameOpt = annotation.getName();
            if (nameOpt.isEmpty()) {
                continue;
            }
            if (annotationName.equals(nameOpt.get())) {
                Optional<ModuleSymbol> moduleOpt = annotation.getModule();
                if (moduleOpt.isPresent() && isWorkflowModule(moduleOpt.get())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Checks if an expression references a function with a specific workflow annotation.
     *
     * @param expression     the expression node
     * @param semanticModel  the semantic model
     * @param annotationName the annotation name to check for
     * @return true if the expression references a function with the annotation
     */
    public static boolean hasWorkflowAnnotation(ExpressionNode expression, SemanticModel semanticModel,
                                                 String annotationName) {
        Optional<Symbol> symbolOpt = semanticModel.symbol(expression);
        if (symbolOpt.isEmpty() || symbolOpt.get().kind() != SymbolKind.FUNCTION) {
            return false;
        }
        FunctionSymbol functionSymbol = (FunctionSymbol) symbolOpt.get();
        return hasWorkflowAnnotation(functionSymbol, annotationName);
    }

    /**
     * Checks if the type is workflow:Context from ballerina/workflow module.
     *
     * @param typeSymbol the type symbol to check
     * @return true if it's the workflow Context type
     */
    public static boolean isContextType(TypeSymbol typeSymbol) {
        if (typeSymbol.typeKind() != TypeDescKind.TYPE_REFERENCE) {
            return false;
        }
        
        TypeReferenceTypeSymbol typeRef = (TypeReferenceTypeSymbol) typeSymbol;
        Optional<String> nameOpt = typeRef.getName();
        if (nameOpt.isEmpty() || !WorkflowConstants.CONTEXT_TYPE.equals(nameOpt.get())) {
            return false;
        }
        
        Optional<ModuleSymbol> moduleOpt = typeRef.getModule();
        return moduleOpt.isPresent() && isWorkflowModule(moduleOpt.get());
    }

    // A user client whose remote method only shares a workflow:Context method's name is not a workflow call.
    public static boolean isContextCall(RemoteMethodCallActionNode remoteCall, SemanticModel semanticModel) {
        return semanticModel.typeOf(remoteCall.expression()).map(WorkflowPluginUtils::isContextType).orElse(false);
    }

    /**
     * Resolves type references to get the actual underlying type.
     *
     * @param typeSymbol the type symbol which may be a type reference
     * @return the resolved type (unwrapped from type reference if applicable)
     */
    public static TypeSymbol resolveTypeReference(TypeSymbol typeSymbol) {
        if (typeSymbol.typeKind() == TypeDescKind.TYPE_REFERENCE) {
            return ((TypeReferenceTypeSymbol) typeSymbol).typeDescriptor();
        }
        return typeSymbol;
    }

    // The T an event was declared with. A multiple wait widens the future's T to T|error in place on the record
    // field's own type, so every function using that record sees the widened type, wherever the wait is. The
    // field's source decides: error is dropped unless the source declares it. Without the source, as for a
    // record from another package, the type is kept as it is.
    public static TypeSymbol declaredEventType(RecordFieldSymbol field, TypeSymbol innerType, Package currentPackage,
                                               PackageCompilation compilation, SemanticModel semanticModel) {
        boolean declaresError = declaresErrorPayload(field, currentPackage, compilation).orElse(true);
        return declaresError ? innerType : eventPayloadType(innerType, semanticModel);
    }

    private static Optional<Boolean> declaresErrorPayload(RecordFieldSymbol field, Package currentPackage,
                                                          PackageCompilation compilation) {
        return sourceOf(field, currentPackage, compilation)
                .flatMap(source -> enclosing(source.node(), RecordFieldNode.class)
                        .flatMap(recordField -> futureMentionsError(recordField.typeName(), source.semanticModel(),
                                currentPackage, compilation, 0)));
    }

    // A future type, written out or through a type definition such as `type Note future<string|error>;`.
    private static Optional<Boolean> futureMentionsError(Node typeNode, SemanticModel semanticModel,
                                                         Package currentPackage, PackageCompilation compilation,
                                                         int depth) {
        if (depth > MAX_TYPE_DEFINITION_HOPS) {
            return Optional.empty();
        }
        if (typeNode instanceof ParameterizedTypeDescriptorNode future
                && future.kind() == SyntaxKind.FUTURE_TYPE_DESC) {
            return future.typeParamNode().map(param -> mentionsError(param.typeNode(), semanticModel));
        }
        if (typeNode instanceof SimpleNameReferenceNode || typeNode instanceof QualifiedNameReferenceNode) {
            return semanticModel.symbol(typeNode)
                    .filter(TypeDefinitionSymbol.class::isInstance)
                    .flatMap(definition -> sourceOf(definition, currentPackage, compilation))
                    .flatMap(source -> enclosing(source.node(), TypeDefinitionNode.class)
                            .flatMap(definition -> futureMentionsError(definition.typeDescriptor(),
                                    source.semanticModel(), currentPackage, compilation, depth + 1)));
        }
        return Optional.empty();
    }

    private record SourceNode(Node node, SemanticModel semanticModel) {
    }

    // The syntax node a symbol declared in this package was read from, with its module's semantic model.
    private static Optional<SourceNode> sourceOf(Symbol symbol, Package currentPackage,
                                                 PackageCompilation compilation) {
        Optional<Location> location = symbol.getLocation();
        Optional<ModuleSymbol> owner = symbol.getModule();
        if (location.isEmpty() || owner.isEmpty() || currentPackage == null || compilation == null
                || !owner.get().id().orgName().equals(currentPackage.packageOrg().value())
                || !owner.get().id().packageName().equals(currentPackage.packageName().value())) {
            return Optional.empty();
        }
        String fileName = location.get().lineRange().fileName();
        for (Module module : currentPackage.modules()) {
            if (!module.moduleName().toString().equals(owner.get().id().moduleName())) {
                continue;
            }
            List<DocumentId> documentIds = new ArrayList<>(module.documentIds());
            documentIds.addAll(module.testDocumentIds());
            for (DocumentId documentId : documentIds) {
                Document document = module.document(documentId);
                if (document.name().equals(fileName)) {
                    ModulePartNode root = document.syntaxTree().rootNode();
                    return Optional.of(new SourceNode(root.findNode(location.get().textRange()),
                            compilation.getSemanticModel(module.moduleId())));
                }
            }
        }
        return Optional.empty();
    }

    private static <T extends Node> Optional<T> enclosing(Node node, Class<T> kind) {
        for (Node current = node; current != null; current = current.parent()) {
            if (kind.isInstance(current)) {
                return Optional.of(kind.cast(current));
            }
        }
        return Optional.empty();
    }

    private static boolean mentionsError(Node typeNode, SemanticModel semanticModel) {
        if (typeNode.kind() == SyntaxKind.ERROR_TYPE_DESC) {
            return true;
        }
        if (typeNode instanceof UnionTypeDescriptorNode union) {
            return mentionsError(union.leftTypeDesc(), semanticModel)
                    || mentionsError(union.rightTypeDesc(), semanticModel);
        }
        if (typeNode instanceof IntersectionTypeDescriptorNode intersection) {
            return mentionsError(intersection.leftTypeDesc(), semanticModel)
                    || mentionsError(intersection.rightTypeDesc(), semanticModel);
        }
        if (typeNode instanceof ParenthesisedTypeDescriptorNode parenthesised) {
            return mentionsError(parenthesised.typedesc(), semanticModel);
        }
        if (typeNode instanceof OptionalTypeDescriptorNode optional) {
            return mentionsError(optional.typeDescriptor(), semanticModel);
        }
        if (typeNode instanceof SimpleNameReferenceNode || typeNode instanceof QualifiedNameReferenceNode) {
            // A named type is its own type, so the widening of the future's T does not reach it.
            Optional<Symbol> symbol = semanticModel.symbol(typeNode);
            TypeSymbol named = symbol.filter(TypeDefinitionSymbol.class::isInstance)
                    .map(s -> ((TypeDefinitionSymbol) s).typeDescriptor())
                    .orElse(symbol.filter(TypeSymbol.class::isInstance).map(TypeSymbol.class::cast).orElse(null));
            return named != null && hasErrorMember(named);
        }
        return false;
    }

    private static boolean hasErrorMember(TypeSymbol typeSymbol) {
        TypeSymbol resolved = resolveTypeReference(typeSymbol);
        if (resolved.typeKind() == TypeDescKind.ERROR) {
            return true;
        }
        return resolved instanceof UnionTypeSymbol union
                && union.memberTypeDescriptors().stream().anyMatch(WorkflowPluginUtils::hasErrorMember);
    }

    // Drops error from an event's T|error; declaredEventType decides when that gives back the declared T.
    public static TypeSymbol eventPayloadType(TypeSymbol innerType, SemanticModel semanticModel) {
        TypeSymbol resolved = resolveTypeReference(innerType);
        if (resolved.typeKind() != TypeDescKind.UNION) {
            return innerType;
        }
        List<TypeSymbol> members = ((UnionTypeSymbol) resolved).memberTypeDescriptors();
        List<TypeSymbol> payload = members.stream()
                .filter(member -> resolveTypeReference(member).typeKind() != TypeDescKind.ERROR)
                .toList();
        if (payload.isEmpty() || payload.size() == members.size()) {
            return innerType;
        }
        if (payload.size() == 1) {
            return payload.get(0);
        }
        return semanticModel.types().builder().UNION_TYPE.withMemberTypes(payload.toArray(new TypeSymbol[0])).build();
    }

    /**
     * Checks if a type is a subtype of anydata using the compiler's built-in type checking.
     *
     * @param typeSymbol    the type symbol to check
     * @param semanticModel the semantic model
     * @return true if the type is a subtype of anydata
     */
    public static boolean isSubtypeOfAnydata(TypeSymbol typeSymbol, SemanticModel semanticModel) {
        return typeSymbol.subtypeOf(semanticModel.types().ANYDATA);
    }

    /**
     * Checks if a type is a subtype of anydata or error using the compiler's built-in type checking.
     * This handles union types like `string|error` where each member must be either anydata or error.
     *
     * @param typeSymbol    the type symbol to check
     * @param semanticModel the semantic model
     * @return true if the type is a subtype of anydata or error
     */
    public static boolean isSubtypeOfAnydataOrError(TypeSymbol typeSymbol, SemanticModel semanticModel) {
        // For union types like `string|error`, check each member
        if (typeSymbol.typeKind() == TypeDescKind.UNION) {
            io.ballerina.compiler.api.symbols.UnionTypeSymbol unionType = 
                    (io.ballerina.compiler.api.symbols.UnionTypeSymbol) typeSymbol;
            return unionType.memberTypeDescriptors().stream()
                    .allMatch(member -> isSubtypeOfAnydataOrError(member, semanticModel));
        }
        
        // Handle type references
        if (typeSymbol.typeKind() == TypeDescKind.TYPE_REFERENCE) {
            TypeSymbol resolved = resolveTypeReference(typeSymbol);
            return isSubtypeOfAnydataOrError(resolved, semanticModel);
        }
        
        // Check if it's a subtype of anydata or error
        return typeSymbol.subtypeOf(semanticModel.types().ANYDATA) 
                || typeSymbol.subtypeOf(semanticModel.types().ERROR);
    }

    /**
     * Returns {@code true} when the given type is (or resolves to) a
     * {@code client object} type. Type references and intersections introduced
     * by client declarations (e.g. {@code readonly & ClientObject}) are
     * dereferenced.
     *
     * <p>Used to recognize activity parameters whose values must be
     * module-level final client references rather than anydata.
     */
    public static boolean isClientObjectType(TypeSymbol typeSymbol) {
        TypeSymbol resolved = resolveTypeReference(typeSymbol);
        if (resolved.typeKind() == TypeDescKind.INTERSECTION) {
            // e.g. readonly & ClientObject — pick the object member.
            io.ballerina.compiler.api.symbols.IntersectionTypeSymbol intersection =
                    (io.ballerina.compiler.api.symbols.IntersectionTypeSymbol) resolved;
            for (TypeSymbol member : intersection.memberTypeDescriptors()) {
                if (isClientObjectType(member)) {
                    return true;
                }
            }
            return false;
        }
        if (resolved.typeKind() == TypeDescKind.UNION) {
            io.ballerina.compiler.api.symbols.UnionTypeSymbol union =
                    (io.ballerina.compiler.api.symbols.UnionTypeSymbol) resolved;
            for (TypeSymbol member : union.memberTypeDescriptors()) {
                if (!isClientObjectType(member)) {
                    return false;
                }
            }
            return !union.memberTypeDescriptors().isEmpty();
        }
        if (resolved.typeKind() != TypeDescKind.OBJECT) {
            return false;
        }
        ObjectTypeSymbol objectType = (ObjectTypeSymbol) resolved;
        return objectType.qualifiers().contains(Qualifier.CLIENT);
    }

    /**
     * Returns {@code true} when {@code symbol} is a module-level
     * {@code final} variable whose type is a {@code client object}.
     *
     * <p>Used by the call-site validator to ensure that any activity argument
     * whose declared parameter type is a client object resolves to a
     * registered, immutable, top-level client reference.
     */
    public static boolean isModuleLevelFinalClient(Symbol symbol) {
        if (symbol == null || symbol.kind() != SymbolKind.VARIABLE) {
            return false;
        }
        VariableSymbol varSymbol = (VariableSymbol) symbol;
        // Module-level: enclosed by a ModuleSymbol (not a function/block scope).
        if (varSymbol.getModule().isEmpty()) {
            return false;
        }
        if (!hasQualifier(varSymbol, Qualifier.FINAL)
                && !hasQualifier(varSymbol, Qualifier.CONFIGURABLE)) {
            return false;
        }
        return isClientObjectType(varSymbol.typeDescriptor());
    }

    /**
     * Returns {@code true} when {@code symbol} carries the given qualifier.
     */
    public static boolean hasQualifier(Qualifiable symbol, Qualifier qualifier) {
        return symbol.qualifiers().contains(qualifier);
    }

    /**
     * Returns {@code true} when the given type is (or resolves to) the {@code ai:ModelProvider} object type from
     * {@code ballerina/ai}, either directly or through type inclusion ({@code *ai:ModelProvider}) — the standard way
     * model provider implementations are declared.
     *
     * @param typeSymbol the type symbol to check
     * @return true when the type is a model provider
     */
    public static boolean isModelProviderType(TypeSymbol typeSymbol) {
        return isModelProviderTypeInner(typeSymbol, 0);
    }

    private static boolean isModelProviderTypeInner(TypeSymbol typeSymbol, int depth) {
        if (typeSymbol == null || depth > 6) {
            return false;
        }
        if (typeSymbol.typeKind() == TypeDescKind.TYPE_REFERENCE) {
            TypeReferenceTypeSymbol typeRef = (TypeReferenceTypeSymbol) typeSymbol;
            if (isAiModelProviderReference(typeRef)) {
                return true;
            }
            return isModelProviderTypeInner(typeRef.typeDescriptor(), depth + 1);
        }
        if (typeSymbol.typeKind() == TypeDescKind.INTERSECTION) {
            io.ballerina.compiler.api.symbols.IntersectionTypeSymbol intersection =
                    (io.ballerina.compiler.api.symbols.IntersectionTypeSymbol) typeSymbol;
            for (TypeSymbol member : intersection.memberTypeDescriptors()) {
                if (isModelProviderTypeInner(member, depth + 1)) {
                    return true;
                }
            }
            return false;
        }
        if (typeSymbol instanceof ObjectTypeSymbol objectType) {
            for (TypeSymbol inclusion : objectType.typeInclusions()) {
                if (isModelProviderTypeInner(inclusion, depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isAiModelProviderReference(TypeReferenceTypeSymbol typeRef) {
        Optional<String> nameOpt = typeRef.getName();
        if (nameOpt.isEmpty() || !WorkflowConstants.MODEL_PROVIDER_TYPE.equals(nameOpt.get())) {
            return false;
        }
        Optional<ModuleSymbol> moduleOpt = typeRef.getModule();
        if (moduleOpt.isEmpty()) {
            return false;
        }
        ModuleSymbol module = moduleOpt.get();
        Optional<String> moduleNameOpt = module.getName();
        return moduleNameOpt.isPresent() && WorkflowConstants.AI_PACKAGE_NAME.equals(moduleNameOpt.get())
                && WorkflowConstants.AI_PACKAGE_ORG.equals(module.id().orgName());
    }

    /**
     * Resolves an expression to a function symbol carrying the @Workflow annotation.
     *
     * @param expression    the expression referencing the workflow function
     * @param semanticModel the semantic model
     * @return the function symbol, or empty when the expression does not resolve to a
     *         function with the @Workflow annotation
     */
    public static Optional<FunctionSymbol> getWorkflowFunctionSymbol(ExpressionNode expression,
                                                                     SemanticModel semanticModel) {
        Optional<Symbol> symbolOpt = semanticModel.symbol(expression);
        if (symbolOpt.isEmpty() || symbolOpt.get().kind() != SymbolKind.FUNCTION) {
            return Optional.empty();
        }
        FunctionSymbol functionSymbol = (FunctionSymbol) symbolOpt.get();
        if (!hasWorkflowAnnotation(functionSymbol, WorkflowConstants.PROCESS_ANNOTATION)) {
            return Optional.empty();
        }
        return Optional.of(functionSymbol);
    }

    /**
     * Returns {@code true} when the type is a record whose every field is a
     * {@code future<T>} — i.e., a workflow events record.
     */
    public static boolean isEventsRecordType(TypeSymbol typeSymbol) {
        TypeSymbol resolved = resolveTypeReference(typeSymbol);
        if (resolved.typeKind() != TypeDescKind.RECORD
                || !(resolved instanceof RecordTypeSymbol recordType)) {
            return false;
        }
        if (recordType.fieldDescriptors().isEmpty()) {
            return false;
        }
        return recordType.fieldDescriptors().values().stream()
                .allMatch(f -> resolveTypeReference(f.typeDescriptor()).typeKind() == TypeDescKind.FUTURE);
    }

    /**
     * Finds the events record parameter of a workflow function — the record parameter
     * whose every field is a {@code future<T>}.
     *
     * @param functionSymbol the workflow function symbol
     * @return the events record type, or empty when the function has no events parameter
     */
    public static Optional<RecordTypeSymbol> getEventsRecordType(FunctionSymbol functionSymbol) {
        Optional<List<ParameterSymbol>> paramsOpt = functionSymbol.typeDescriptor().params();
        if (paramsOpt.isEmpty()) {
            return Optional.empty();
        }
        for (ParameterSymbol param : paramsOpt.get()) {
            if (isEventsRecordType(param.typeDescriptor())) {
                return Optional.of((RecordTypeSymbol) resolveTypeReference(param.typeDescriptor()));
            }
        }
        return Optional.empty();
    }

    /**
     * Finds the declared input parameter of a workflow function: the first parameter
     * that is neither a {@code workflow:Context} nor an events record.
     *
     * @param functionSymbol the workflow function symbol
     * @return the input parameter, or empty when the function takes no input
     */
    public static Optional<ParameterSymbol> getInputParameter(FunctionSymbol functionSymbol) {
        Optional<List<ParameterSymbol>> paramsOpt = functionSymbol.typeDescriptor().params();
        if (paramsOpt.isEmpty()) {
            return Optional.empty();
        }
        for (ParameterSymbol param : paramsOpt.get()) {
            TypeSymbol paramType = param.typeDescriptor();
            if (isContextType(paramType) || isEventsRecordType(paramType)) {
                continue;
            }
            return Optional.of(param);
        }
        return Optional.empty();
    }

    /**
     * Returns {@code true} when a constructor expression of the given syntax kind could produce
     * a value of {@code declaredType}. This is a shape-level check only: a mapping constructor
     * needs a mapping-compatible type (record/map/json/anydata), a list constructor a
     * list-compatible type (array/tuple/json/anydata), and a table constructor a
     * table-compatible type (table/anydata). Member-level validation is not attempted because
     * constructor expressions are contextually typed against the library's {@code anydata}
     * parameter, so their inferred static type cannot be compared with {@code subtypeOf}
     * without false positives.
     *
     * @param declaredType    the declared target type
     * @param constructorKind the constructor expression's syntax kind
     * @return whether the declared type can accept a value of the constructor's shape
     */
    public static boolean canAcceptConstructorExpression(TypeSymbol declaredType, SyntaxKind constructorKind) {
        TypeSymbol resolved = resolveTypeReference(declaredType);
        TypeDescKind kind = resolved.typeKind();

        // Broad types accept every constructor shape.
        if (kind == TypeDescKind.ANYDATA || kind == TypeDescKind.ANY || kind == TypeDescKind.READONLY) {
            return true;
        }
        // json accepts mappings and lists but not tables (table is not a subtype of json).
        if (kind == TypeDescKind.JSON) {
            return constructorKind != SyntaxKind.TABLE_CONSTRUCTOR;
        }
        if (kind == TypeDescKind.UNION) {
            return ((io.ballerina.compiler.api.symbols.UnionTypeSymbol) resolved).memberTypeDescriptors().stream()
                    .anyMatch(member -> canAcceptConstructorExpression(member, constructorKind));
        }
        if (kind == TypeDescKind.INTERSECTION) {
            // e.g. readonly & OrderInput — every non-readonly member must accept the shape.
            return ((io.ballerina.compiler.api.symbols.IntersectionTypeSymbol) resolved).memberTypeDescriptors()
                    .stream()
                    .allMatch(member -> resolveTypeReference(member).typeKind() == TypeDescKind.READONLY
                            || canAcceptConstructorExpression(member, constructorKind));
        }
        return switch (constructorKind) {
            case MAPPING_CONSTRUCTOR -> kind == TypeDescKind.RECORD || kind == TypeDescKind.MAP;
            case LIST_CONSTRUCTOR -> kind == TypeDescKind.ARRAY || kind == TypeDescKind.TUPLE;
            case TABLE_CONSTRUCTOR -> kind == TypeDescKind.TABLE;
            default -> true;
        };
    }

    /**
     * Returns a human-readable description of a constructor expression kind for use in
     * type-mismatch diagnostic messages.
     */
    public static String describeConstructorExpression(SyntaxKind constructorKind) {
        return switch (constructorKind) {
            case MAPPING_CONSTRUCTOR -> "a mapping value";
            case LIST_CONSTRUCTOR -> "a list value";
            case TABLE_CONSTRUCTOR -> "a table value";
            default -> "an incompatible value";
        };
    }

    /**
     * Returns {@code true} when the given node sits inside the body of a function carrying the
     * {@code @Workflow} annotation. Used to reject client verbs ({@code workflow:run},
     * {@code workflow:sendData}) inside workflow bodies, where the child-workflow context
     * methods must be used instead.
     *
     * @param node          the syntax node to check
     * @param semanticModel the semantic model
     * @return true when an enclosing function definition has the @Workflow annotation
     */
    public static boolean isInsideWorkflowFunction(Node node, SemanticModel semanticModel) {
        Node current = node.parent();
        while (current != null) {
            if (current instanceof FunctionDefinitionNode functionNode) {
                return hasWorkflowAnnotation(functionNode, semanticModel,
                        WorkflowConstants.PROCESS_ANNOTATION);
            }
            current = current.parent();
        }
        return false;
    }

    /**
     * Receives the outcomes of {@link #validateWorkflowCallInput}. Each caller maps the outcomes
     * onto its own diagnostic codes and message arguments.
     */
    public interface WorkflowCallInputListener {

        /**
         * The target argument does not resolve to a function carrying the @Workflow annotation.
         *
         * @param location the target argument's location
         */
        void onNonWorkflowTarget(Location location);

        /**
         * A non-nil input was passed but the workflow function declares no input parameter.
         *
         * @param location     the input argument's location
         * @param workflowName the target workflow function's name
         */
        void onUnexpectedInput(Location location, String workflowName);

        /**
         * The input's type (or constructor shape) cannot be accepted by the declared input type.
         *
         * @param location              the input argument's location
         * @param workflowName          the target workflow function's name
         * @param declaredTypeSignature the declared input parameter type's signature
         * @param actualDescription     the offending input's type signature or shape description
         */
        void onInputTypeMismatch(Location location, String workflowName, String declaredTypeSignature,
                                 String actualDescription);
    }

    /**
     * Shared validation for calls that start a workflow function with an input value
     * ({@code workflow:run} and the child-workflow context methods): the target argument must be
     * a @Workflow function, and the input argument must fit the target's declared input parameter.
     * Constructor expressions (mapping/list/table) are typed by their contextually expected type
     * ({@code anydata} here), so only their shape is validated — member-level conversion is handled
     * by the runtime. Explicit nil is only valid when the declared input type is nilable; the
     * subtype check covers that, since nil is a subtype of any nilable type.
     *
     * @param arguments                the call's argument list
     * @param targetParamName          the declared name of the workflow-function parameter (for named args)
     * @param inputParamName           the declared name of the input parameter (for named args)
     * @param semanticModel            the semantic model
     * @param flagOmittedRequiredInput when {@code true}, an omitted input argument is flagged if the
     *                                 target declares a required input parameter that nil cannot satisfy
     *                                 (the child-workflow methods; {@code workflow:run} historically
     *                                 allows omission)
     * @param listener                 receives the validation outcomes to report as diagnostics
     */
    public static void validateWorkflowCallInput(SeparatedNodeList<FunctionArgumentNode> arguments,
                                                 String targetParamName, String inputParamName,
                                                 SemanticModel semanticModel,
                                                 boolean flagOmittedRequiredInput,
                                                 WorkflowCallInputListener listener) {
        validateWorkflowCallInput(arguments, targetParamName, inputParamName, 1, semanticModel,
                flagOmittedRequiredInput, listener);
    }

    /**
     * As above, for a call whose input is not the second positional argument — `runWithId` puts
     * the instance id there and the input third.
     *
     * @param inputPosition the input's positional index
     */
    public static void validateWorkflowCallInput(SeparatedNodeList<FunctionArgumentNode> arguments,
                                                 String targetParamName, String inputParamName,
                                                 int inputPosition, SemanticModel semanticModel,
                                                 boolean flagOmittedRequiredInput,
                                                 WorkflowCallInputListener listener) {
        if (arguments.isEmpty()) {
            return;
        }
        ExpressionNode targetExpr = WorkflowFunctionCallUtils.getArgumentExpression(
                arguments, 0, targetParamName);
        if (targetExpr == null) {
            return;
        }

        Optional<FunctionSymbol> workflowFuncOpt = getWorkflowFunctionSymbol(targetExpr, semanticModel);
        if (workflowFuncOpt.isEmpty()) {
            listener.onNonWorkflowTarget(targetExpr.location());
            return;
        }
        FunctionSymbol workflowFunc = workflowFuncOpt.get();
        String workflowName = workflowFunc.getName().orElse("");

        ExpressionNode inputExpr = WorkflowFunctionCallUtils.getArgumentExpression(
                arguments, inputPosition, inputParamName);
        if (inputExpr == null) {
            // Omitted input reaches the target as nil. Flag it when the target declares a
            // required input parameter that nil cannot satisfy.
            Optional<ParameterSymbol> requiredParam = getInputParameter(workflowFunc);
            if (flagOmittedRequiredInput && requiredParam.isPresent()
                    && requiredParam.get().paramKind() == ParameterKind.REQUIRED) {
                TypeSymbol declaredType = requiredParam.get().typeDescriptor();
                if (!semanticModel.types().NIL.subtypeOf(declaredType)) {
                    listener.onInputTypeMismatch(targetExpr.location(), workflowFunc.getName().orElse(""),
                            declaredType.signature(), "()");
                }
            }
            return;
        }

        Optional<TypeSymbol> inputTypeOpt = semanticModel.typeOf(inputExpr);
        if (inputTypeOpt.isEmpty()) {
            return;
        }
        TypeSymbol inputType = inputTypeOpt.get();
        boolean isNilInput = resolveTypeReference(inputType).typeKind() == TypeDescKind.NIL;

        Optional<ParameterSymbol> inputParamOpt = getInputParameter(workflowFunc);
        if (inputParamOpt.isEmpty()) {
            // Explicit nil means "no input" and is fine for a no-input workflow;
            // any other value has nowhere to go.
            if (!isNilInput) {
                listener.onUnexpectedInput(inputExpr.location(), workflowName);
            }
            return;
        }
        TypeSymbol declaredInputType = inputParamOpt.get().typeDescriptor();

        if (inputExpr.kind() == SyntaxKind.MAPPING_CONSTRUCTOR
                || inputExpr.kind() == SyntaxKind.LIST_CONSTRUCTOR
                || inputExpr.kind() == SyntaxKind.TABLE_CONSTRUCTOR) {
            if (!canAcceptConstructorExpression(declaredInputType, inputExpr.kind())) {
                listener.onInputTypeMismatch(inputExpr.location(), workflowName,
                        declaredInputType.signature(), describeConstructorExpression(inputExpr.kind()));
            }
            return;
        }

        if (!inputType.subtypeOf(declaredInputType)) {
            listener.onInputTypeMismatch(inputExpr.location(), workflowName,
                    declaredInputType.signature(), inputType.signature());
        }
    }
}
