package org.perlonjava.frontend.parser;

import org.perlonjava.frontend.astnode.*;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;
import org.perlonjava.runtime.runtimetypes.RuntimeCode;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.runtimetypes.RuntimeScalarType;

import java.util.ArrayList;
import java.util.List;

/**
 * ClassTransformer transforms Perl 5.38+ class syntax into standard Perl OO code.
 * <p>
 * This class is responsible for transforming the modern Perl class syntax
 * (introduced in Perl 5.38) into traditional Perl object-oriented code.
 * The transformation happens at parse time, converting:
 * - field declarations into instance variable initialization
 * - automatic constructor generation with named parameters
 * - reader method generation for fields with :reader attribute
 * - method declarations with implicit $self injection
 * - ADJUST blocks for post-construction initialization (TODO)
 * <p>
 * Example transformation:
 * <pre>
 * class Point {
 *     field $x :param :reader;
 *     field $y :param :reader = 0;
 *     method distance { ... }
 * }
 * </pre>
 * <p>
 * Becomes equivalent to:
 * <pre>
 * package Point;
 * sub new {
 *     my $class = shift;
 *     my %args = @_;
 *     my $self = bless {}, $class;
 *     $self->{x} = $args{x};
 *     $self->{y} = $args{y} // 0;
 *     return $self;
 * }
 * sub x { $_[0]->{x} }
 * sub y { $_[0]->{y} }
 * sub distance { my $self = shift; ... }
 * </pre>
 *
 * @author PerlOnJava team
 * @since 2024
 */
public class ClassTransformer {

    /**
     * Transform a class block by processing fields, generating constructor and accessors.
     * This method performs the following transformations:
     * 1. Collects all field declarations and removes them from the block
     * 2. Pre-declares a constructor to make it visible to the parser
     * 3. Generates a constructor if one doesn't exist
     * 4. Generates reader methods for fields with :reader attribute
     * 5. Transforms regular methods to inject implicit $self
     *
     * @param block     The class block to transform
     * @param className The name of the class
     * @param parser    The parser context for bytecode generation
     * @return The transformed block with generated methods
     */
    public static BlockNode transformClassBlock(BlockNode block, String className, Parser parser) {
        // Pre-declare the constructor immediately so it's visible to the parser
        // This is like doing "sub new;" in Perl
        predeclareConstructor(className);
        // Collect field nodes and other statements
        List<OperatorNode> fields = new ArrayList<>();
        List<Node> otherStatements = new ArrayList<>();
        List<SubroutineNode> methods = new ArrayList<>();

        // Get ADJUST blocks from parser (they were stored as anonymous subs by SpecialBlockParser)
        List<Node> adjustNodes = new ArrayList<>(parser.classAdjustBlocks);
        parser.classAdjustBlocks.clear(); // Clear for next class
        List<Node> buildNodes = new ArrayList<>(parser.classBuildBlocks);
        parser.classBuildBlocks.clear();
        List<Node> adjustParamsNodes = new ArrayList<>(parser.classAdjustParamsBlocks);
        parser.classAdjustParamsBlocks.clear();

        SubroutineNode existingConstructor = null;

        // Scan the block for fields, methods, and existing constructor
        for (Node element : block.elements) {
            if (element instanceof OperatorNode opNode && "field".equals(opNode.operator)) {
                fields.add(opNode);
                // Don't add fields to otherStatements - they're transformed
            } else if (element instanceof SubroutineNode subNode) {
                if ("new".equals(subNode.name)) {
                    existingConstructor = subNode;
                    otherStatements.add(element); // Keep existing constructor
                } else if (subNode.getBooleanAnnotation("classBuildBlock")) {
                    // Included in the generated constructor below.
                } else if (subNode.getBooleanAnnotation("isMethod")) {
                    methods.add(subNode);
                    // Don't add methods to otherStatements - they'll be transformed
                } else {
                    otherStatements.add(element); // Regular subroutines
                }
            } else if (element instanceof BinaryOperatorNode binOp && "=".equals(binOp.operator)) {
                // Check if this is a lexical method assignment (my $name__lexmethod_123 = sub {...})
                if (binOp.right instanceof SubroutineNode subNode
                        && subNode.getBooleanAnnotation("isMethod")) {
                    // This is a lexical method - transform it to inject $self and handle fields
                    transformMethod(subNode, fields);
                    otherStatements.add(element); // Keep the assignment with transformed method
                } else {
                    otherStatements.add(element);
                }
            } else {
                otherStatements.add(element);
            }
        }

        // Clear the block and rebuild it
        block.elements.clear();

        // Add the package declaration back (it's always first)
        OperatorNode packageDecl = null;
        if (!otherStatements.isEmpty() && otherStatements.get(0) instanceof OperatorNode opNode
                && ("class".equals(opNode.operator) || "role".equals(opNode.operator)
                    || "package".equals(opNode.operator))) {
            packageDecl = opNode;
            block.elements.add(otherStatements.remove(0));
        }

        if (packageDecl != null && "class".equals(packageDecl.operator)) {
            FieldRegistry.setStrictParameters(className, packageDecl.getBooleanAnnotation("strictParams"));
            FieldRegistry.setHashRepresentation(className,
                    "HASH".equals(packageDecl.getAnnotation("repr")));
            FieldRegistry.setKeyRepresentation(className,
                    "keys".equals(packageDecl.getAnnotation("repr")));
            FieldRegistry.setBuildArgs(className,
                    GlobalVariable.existsGlobalCodeRef(className + "::BUILDARGS")
                    || methods.stream().anyMatch(sub -> isBuildArgsMethod(sub.name))
                    || otherStatements.stream()
                            .anyMatch(node -> node instanceof SubroutineNode sub && isBuildArgsMethod(sub.name)));
        }

        // Set up inheritance if :isa() attribute was specified
        if (packageDecl != null) {
            boolean structClass = packageDecl.getBooleanAnnotation("struct");
            boolean structReadonly = packageDecl.getBooleanAnnotation("structReadonly");
            if (structClass) {
                for (OperatorNode field : fields) {
                    if (!"$".equals(field.getAnnotation("sigil"))) {
                        throw PerlCompilerException.withSourceLocation(field.getIndex(),
                                ":Struct only supports scalar fields", parser.ctx.errorUtil);
                    }
                    field.setAnnotation("attr:param", "");
                    if (structReadonly) {
                        field.setAnnotation("attr:reader", "");
                    }
                }
            }
            String parentClass = (String) packageDecl.getAnnotation("parentClass");
            @SuppressWarnings("unchecked")
            List<String> doesRoles = (List<String>) packageDecl.getAnnotation("doesRoles");
            List<String> isaClasses = new ArrayList<>();
            if (parentClass != null) {
                isaClasses.add(parentClass);
                // Register parent-child relationship in FieldRegistry
                FieldRegistry.registerParentClass(className, parentClass);
            }
            if (doesRoles != null) {
                isaClasses.addAll(doesRoles);
            }
            if (!isaClasses.isEmpty()) {
                // Roles participate in method lookup through the class ISA list.
                Node isaAssignment = generateIsaAssignment(className, isaClasses);
                block.elements.add(isaAssignment);
            }
            // Perl classes expose @ISA for introspection but do not permit it
            // to be altered after the declaration (including classes without
            // a :isa attribute).
            block.elements.add(generateReadonlyIsa(className));
        }

        validateParameterNames(fields, className, parser);

        // Transform user-defined methods but DEFER their registration
        // They'll be registered AFTER scope exit in StatementParser
        // Unlike generated methods, they DON'T use filtering (can capture class-level lexicals)
        List<SubroutineNode> deferredMethods = new ArrayList<>();
        for (SubroutineNode method : methods) {
            transformMethod(method, fields);
            block.elements.add(method);
            deferredMethods.add(method);
        }
        if (!deferredMethods.isEmpty()) {
            block.setAnnotation("deferredMethods", deferredMethods);
        }

        // Generate constructor and accessors but DEFER their registration
        // These are synthetic methods and should NOT capture class-level lexicals
        // They will be registered AFTER scope exit in StatementParser

        // Generate constructor if not present
        if (existingConstructor == null) {
            FieldRegistry.registerGeneratedConstructor(className);
            SubroutineNode constructor = generateConstructor(
                    fields, className, buildNodes, adjustNodes, adjustParamsNodes);
            block.elements.add(constructor);
            block.setAnnotation("deferredConstructor", constructor);
        } else {
            FieldRegistry.unregisterGeneratedConstructor(className);
        }

        if (packageDecl != null && packageDecl.getBooleanAnnotation("struct")) {
            SubroutineNode newValues = generateStructValuesConstructor(fields, className, parser);
            block.elements.add(newValues);
            block.setAnnotation("deferredStructValuesConstructor", newValues);
        }

        // Generate reader and writer methods
        List<SubroutineNode> deferredAccessors = new ArrayList<>();
        for (OperatorNode field : fields) {
            if (field.getAnnotation("attr:reader") != null) {
                String readerName = (String) field.getAnnotation("attr:reader");
                validateGeneratedMethodName(parser, field,
                        readerName == null || readerName.isEmpty()
                                ? defaultAccessorName((String) field.getAnnotation("name")) : readerName);
                SubroutineNode reader = generateReaderMethod(field, className, parser);
                block.elements.add(reader);
                deferredAccessors.add(reader);
            }

            if (field.getAnnotation("attr:writer") != null) {
                if (!"$".equals(field.getAnnotation("sigil"))) {
                    throw PerlCompilerException.withSourceLocation(field.getIndex(),
                            "Cannot apply a :writer attribute to a non-scalar field",
                            parser.ctx.errorUtil);
                }
                validateGeneratedMethodName(parser, field, (String) field.getAnnotation("attr:writer"));
                SubroutineNode writer = generateWriterMethod(field, className, parser);
                block.elements.add(writer);
                deferredAccessors.add(writer);
            }

            if (field.getAnnotation("attr:accessor") != null) {
                if (!"$".equals(field.getAnnotation("sigil"))) {
                    throw PerlCompilerException.withSourceLocation(field.getIndex(),
                            "Cannot apply a :accessor attribute to a non-scalar field",
                            parser.ctx.errorUtil);
                }
                String accessorName = (String) field.getAnnotation("attr:accessor");
                if (accessorName == null || accessorName.isEmpty()) {
                    accessorName = defaultAccessorName((String) field.getAnnotation("name"));
                }
                validateGeneratedMethodName(parser, field, accessorName);
                SubroutineNode accessor = generateCombinedAccessorMethod(field, className, parser, accessorName);
                block.elements.add(accessor);
                deferredAccessors.add(accessor);
            }
        }
        if (!deferredAccessors.isEmpty()) {
            block.setAnnotation("deferredAccessors", deferredAccessors);
        }

        // Add otherStatements back to the block
        // This includes lexical methods (my method priv { ... }) which are actual code
        // But NOT simple lexical declarations (my $count;) which were already processed
        for (Node stmt : otherStatements) {
            // Skip simple lexical declarations without assignments
            // These are already in the symbol table and don't need to be in the AST
            if (stmt instanceof BinaryOperatorNode binOp && "=".equals(binOp.operator)) {
                // This is an assignment - keep it (includes lexical methods)
                block.elements.add(stmt);
            } else if (stmt instanceof OperatorNode opNode &&
                    ("my".equals(opNode.operator) || "state".equals(opNode.operator) || "our".equals(opNode.operator))) {
                // This is a bare lexical declaration (my $count;) - skip it
                // It's already in the symbol table, and adding it to the AST would cause
                // the constructor to try capturing it as a closure variable
                continue;
            } else {
                // Everything else gets added back
                block.elements.add(stmt);
            }
        }

        // Perl class declarations are successful declarations whose value is
        // true. Keep a class at the end of a module from making require() fail
        // when the interpreter treats the declarations in this block as
        // compile-time-only statements.
        block.elements.add(new NumberNode("1", parser.tokenIndex));

        return block;
    }

    private static void validateGeneratedMethodName(Parser parser, OperatorNode field, String name) {
        if (name == null || name.isEmpty()) {
            return;
        }
        if (!isValidMethodIdentifier(name)) {
            throw PerlCompilerException.withSourceLocation(field.getIndex(),
                    "\"" + name + "\" is not a valid name for a generated method",
                    parser.ctx.errorUtil);
        }
    }

    private static void validateParameterNames(List<OperatorNode> fields, String className, Parser parser) {
        java.util.Set<String> names = FieldRegistry.getParameterNamesInHierarchy(className);
        for (OperatorNode field : fields) {
            String parameter = (String) field.getAnnotation("attr:param");
            if (parameter == null) {
                continue;
            }
            parameter = parameterName(field);
            if (!names.add(parameter)) {
                throw PerlCompilerException.withSourceLocation(field.getIndex(),
                        "Cannot assign :param(" + parameter + ") to field "
                                + field.getAnnotation("sigil") + field.getAnnotation("name")
                                + " because that name is already in use", parser.ctx.errorUtil);
            }
            FieldRegistry.registerParameterName(className, parameter);
        }
    }

    private static boolean isValidMethodIdentifier(String name) {
        if (name.isEmpty()
                || (name.codePointAt(0) != '_' && !Character.isUnicodeIdentifierStart(name.codePointAt(0)))) {
            return false;
        }
        for (int offset = Character.charCount(name.codePointAt(0)); offset < name.length();) {
            int codePoint = name.codePointAt(offset);
            if (codePoint != '_' && !Character.isUnicodeIdentifierPart(codePoint)) {
                return false;
            }
            offset += Character.charCount(codePoint);
        }
        return true;
    }

    /**
     * Generate a constructor (new) method from field declarations.
     * <p>
     * The generated constructor:
     * 1. Accepts the class name as first argument (for inheritance)
     * 2. Takes remaining arguments as named parameters (%args)
     * 3. If there's a parent class, calls SUPER::new() to get the blessed object
     * 4. Otherwise, blesses an empty hashref into the class
     * 5. Initializes only THIS class's fields from parameters or defaults
     * 6. Runs ADJUST blocks for post-construction initialization
     * 7. Returns the blessed object
     *
     * @param fields       List of field declarations with their attributes
     * @param className    The name of the class
     * @param adjustBlocks List of ADJUST blocks to run after field initialization
     * @return A SubroutineNode representing the constructor
     */
    /** Build the current synthetic constructor for a unit class. */
    static SubroutineNode generateUnitClassConstructor(List<OperatorNode> fields, String className) {
        return generateUnitClassConstructor(fields, className, List.of());
    }

    static SubroutineNode generateUnitClassConstructor(
            List<OperatorNode> fields, String className, List<Node> adjustNodes) {
        return generateConstructor(fields, className, List.of(), adjustNodes, List.of());
    }

    /** Apply the implicit receiver setup to a method declared in a unit class. */
    static void transformUnitClassMethod(SubroutineNode method) {
        transformMethod(method, List.of());
    }

    /** Generate field accessors as each field is added to a unit class. */
    static List<SubroutineNode> generateUnitClassFieldAccessors(
            OperatorNode field, String className, Parser parser) {
        List<SubroutineNode> accessors = new ArrayList<>();
        if (field.getAnnotation("attr:reader") != null) {
            String readerName = (String) field.getAnnotation("attr:reader");
            validateGeneratedMethodName(parser, field,
                    readerName == null || readerName.isEmpty()
                            ? defaultAccessorName((String) field.getAnnotation("name")) : readerName);
            accessors.add(generateReaderMethod(field, className, parser));
        }
        if (field.getAnnotation("attr:writer") != null) {
            if (!"$".equals(field.getAnnotation("sigil"))) {
                throw PerlCompilerException.withSourceLocation(field.getIndex(),
                        "Cannot apply a :writer attribute to a non-scalar field", parser.ctx.errorUtil);
            }
            validateGeneratedMethodName(parser, field, (String) field.getAnnotation("attr:writer"));
            accessors.add(generateWriterMethod(field, className, parser));
        }
        if (field.getAnnotation("attr:accessor") != null) {
            if (!"$".equals(field.getAnnotation("sigil"))) {
                throw PerlCompilerException.withSourceLocation(field.getIndex(),
                        "Cannot apply a :accessor attribute to a non-scalar field", parser.ctx.errorUtil);
            }
            String accessorName = (String) field.getAnnotation("attr:accessor");
            if (accessorName == null || accessorName.isEmpty()) {
                accessorName = defaultAccessorName((String) field.getAnnotation("name"));
            }
            validateGeneratedMethodName(parser, field, accessorName);
            accessors.add(generateCombinedAccessorMethod(field, className, parser, accessorName));
        }
        return accessors;
    }

    private static SubroutineNode generateConstructor(
            List<OperatorNode> fields, String className, List<Node> buildNodes,
            List<Node> adjustNodes, List<Node> adjustParamsNodes) {
        List<Node> bodyElements = new ArrayList<>();
        BlockNode body = new BlockNode(bodyElements, 0);
        body.setAnnotation("generatedClassConstructor", Boolean.TRUE);

        // MINIMAL CONSTRUCTOR - Start with just bless {} and return
        // We'll add statements back one by one to identify the bytecode issue

        // Step 1: my $class = shift;  # Get class name from first argument
        ListNode myClassDecl = new ListNode(0);
        OperatorNode myClass = new OperatorNode("my",
                new OperatorNode("$", new IdentifierNode("class", 0), 0), 0);
        ((OperatorNode) myClass.operand).setAnnotation("reuseBytecodeLexicalRegister", Boolean.TRUE);
        myClassDecl.elements.add(myClass);
        OperatorNode shiftOp = new OperatorNode("shift",
                new OperatorNode("@", new IdentifierNode("_", 0), 0), 0);
        BinaryOperatorNode classAssign = new BinaryOperatorNode("=", myClassDecl, shiftOp, 0);
        body.elements.add(classAssign);

        if (FieldRegistry.hasBuildArgs(className)) {
            ListNode buildArgs = new ListNode(0);
            buildArgs.elements.add(new OperatorNode("$", new IdentifierNode("class", 0), 0));
            buildArgs.elements.add(new OperatorNode("@", new IdentifierNode("_", 0), 0));
            OperatorNode buildArgsSub = new OperatorNode("&",
                    new IdentifierNode(className + "::BUILDARGS", 0), 0);
            BinaryOperatorNode buildArgsCall = new BinaryOperatorNode("(", buildArgsSub, buildArgs, 0);
            body.elements.add(new BinaryOperatorNode("=",
                    new OperatorNode("@", new IdentifierNode("_", 0), 0), buildArgsCall, 0));
        }

        // Step 2: Keep named parameters only when fields or ADJUST consume them.
        boolean hasAdjustParams = adjustNodes.stream()
                .anyMatch(adjustNode -> adjustNode.getAnnotation("classAdjustParams") instanceof List<?>);
        boolean buildAcceptsPositionalArguments = !buildNodes.isEmpty()
                && FieldRegistry.getParameterNamesInHierarchy(className).isEmpty()
                && !FieldRegistry.hasStrictParameters(className);
        buildAcceptsPositionalArguments |= FieldRegistry.hasBuildArgs(className)
                && FieldRegistry.getParameterNamesInHierarchy(className).isEmpty()
                && !FieldRegistry.hasStrictParameters(className);
        boolean hasNamedParameters = !FieldRegistry.getParameterNamesInHierarchy(className).isEmpty()
                || FieldRegistry.hasStrictParameters(className)
                || hasAdjustParams
                || !buildAcceptsPositionalArguments;
        if (hasNamedParameters) {
            ListNode myArgsDecl = new ListNode(0);
            OperatorNode myArgs = new OperatorNode("my",
                    new OperatorNode("%", new IdentifierNode("args", 0), 0), 0);
            ((OperatorNode) myArgs.operand).setAnnotation("reuseBytecodeLexicalRegister", Boolean.TRUE);
            myArgsDecl.elements.add(myArgs);
            BinaryOperatorNode argsAssign = new BinaryOperatorNode("=", myArgsDecl,
                    new OperatorNode("@", new IdentifierNode("_", 0), 0), 0);
            body.elements.add(argsAssign);
        }

        boolean adjustConsumesUnknownParameters = adjustNodes.stream()
                .anyMatch(adjustNode -> Boolean.TRUE.equals(adjustNode.getAnnotation("classAdjustSlurpyHash")));
        for (Node adjustParamsNode : adjustParamsNodes) {
            ListNode args = new ListNode(0);
            args.elements.add(new OperatorNode("\\",
                    new OperatorNode("%", new IdentifierNode("args", 0), 0), 0));
            body.elements.add(new BinaryOperatorNode("->", adjustParamsNode, args, 0));
        }
        if (!adjustConsumesUnknownParameters && !buildAcceptsPositionalArguments) {
            Node validateParameters = generateUnknownParameterValidation(className);
            if (validateParameters != null) {
                body.elements.add(validateParameters);
            }
        }

        // Step 3: Create $self - either by calling SUPER::new or blessing empty hash
        ListNode mySelfDecl = new ListNode(0);
        OperatorNode mySelf = new OperatorNode("my",
                new OperatorNode("$", new IdentifierNode("self", 0), 0), 0);
        ((OperatorNode) mySelf.operand).setAnnotation("reuseBytecodeLexicalRegister", Boolean.TRUE);
        mySelfDecl.elements.add(mySelf);

        // Check if this class has a parent (from :isa attribute)
        String parentClass = FieldRegistry.getParentClass(className);

        Node selfValue;
        if (parentClass != null) {
            // A generated parent constructor validates only parameters declared
            // on that parent and its ancestors. Pass it that subset so a child
            // field parameter is not rejected before this constructor initializes
            // it. Preserve all arguments for a user-defined parent constructor.
            String parentArgumentVariable = "args";
            if (FieldRegistry.hasGeneratedConstructor(parentClass)) {
                parentArgumentVariable = "parentArgs";
                OperatorNode parentArgs = new OperatorNode("my",
                        new OperatorNode("%", new IdentifierNode(parentArgumentVariable, 0), 0), 0);
                ((OperatorNode) parentArgs.operand).setAnnotation("reuseBytecodeLexicalRegister", Boolean.TRUE);
                body.elements.add(parentArgs);
                for (String parameterName : FieldRegistry.getParameterNamesInHierarchy(parentClass)) {
                    OperatorNode argsForExists = new OperatorNode("$", new IdentifierNode("args", 0), 0);
                    HashLiteralNode existsKey = new HashLiteralNode(
                            List.of(new StringNode(parameterName, 0)), 0);
                    OperatorNode exists = new OperatorNode("exists",
                            new ListNode(List.of(new BinaryOperatorNode("{", argsForExists, existsKey, 0)), 0), 0);
                    OperatorNode parentArgsForWrite = new OperatorNode("$",
                            new IdentifierNode(parentArgumentVariable, 0), 0);
                    HashLiteralNode writeKey = new HashLiteralNode(
                            List.of(new StringNode(parameterName, 0)), 0);
                    BinaryOperatorNode write = new BinaryOperatorNode("=",
                            new BinaryOperatorNode("{", parentArgsForWrite, writeKey, 0),
                            new BinaryOperatorNode("{", new OperatorNode("$", new IdentifierNode("args", 0), 0),
                                    new HashLiteralNode(List.of(new StringNode(parameterName, 0)), 0), 0), 0);
                    body.elements.add(new IfNode("if", exists,
                            new BlockNode(new ArrayList<>(List.of(write)), 0), null, 0));
                }
            }

            // Call SUPER::new() to get the blessed object with parent fields initialized.
            // The child's own %args remains intact for its field initialization.
            OperatorNode classVar = new OperatorNode("$", new IdentifierNode("class", 0), 0);

            // Create SUPER::new as a method call
            // First create the method name with arguments
            ListNode methodArgs = new ListNode(0);
            methodArgs.elements.add(new OperatorNode("%", new IdentifierNode(parentArgumentVariable, 0), 0));

            // Create SUPER::new(args) as a subroutine call
            OperatorNode superNewCall = new OperatorNode("&",
                    new IdentifierNode("SUPER::new", 0), 0);
            BinaryOperatorNode superNewWithArgs = new BinaryOperatorNode("(",
                    superNewCall, methodArgs, 0);

            // Now create the method call: $class->SUPER::new(%args)
            selfValue = new BinaryOperatorNode("->", classVar, superNewWithArgs, 0);
        } else {
            // Fieldless classes with BUILD or ADJUST blocks may initialise their
            // own instance storage; otherwise use hash storage for subclasses.
            boolean usesBuildStorage = !buildNodes.isEmpty()
                    || !adjustNodes.isEmpty()
                    || !adjustParamsNodes.isEmpty();
            Node emptyInstance = fields.isEmpty() && usesBuildStorage
                    && !FieldRegistry.hasHashRepresentation(className)
                    && !FieldRegistry.hasKeyRepresentation(className)
                    ? new ArrayLiteralNode(List.of(), 0)
                    : new HashLiteralNode(List.of(), 0);
            OperatorNode classVar = new OperatorNode("$", new IdentifierNode("class", 0), 0);
            // Use a distinct internal operator rather than an annotation: generated
            // subroutines are cloned before JVM emission and node annotations do not
            // survive that route.
            selfValue = new BinaryOperatorNode("blessClassInstance", emptyInstance, classVar, 0);
        }

        // my $self = <selfValue>;
        BinaryOperatorNode selfAssign = new BinaryOperatorNode("=", mySelfDecl, selfValue, 0);
        body.elements.add(selfAssign);

        // Step 3: Add field initialization
        // Validate and initialize fields in declaration order. If a later
        // required parameter is absent, Perl destroys the partially
        // initialized instance, so earlier fields and DESTROY can observe
        // their values.
        for (OperatorNode field : fields) {
            if (isRequiredParameterField(field)) {
                String paramName = parameterName(field);
                OperatorNode argsVar = new OperatorNode("$", new IdentifierNode("args", 0), 0);
                HashLiteralNode parameterKey = new HashLiteralNode(
                        List.of(new StringNode(paramName, 0)), 0);
                BinaryOperatorNode parameterAccess = new BinaryOperatorNode("{", argsVar, parameterKey, 0);
                OperatorNode exists = new OperatorNode("exists",
                        new ListNode(List.of(parameterAccess), 0), 0);
                OperatorNode missing = new OperatorNode("!", exists, 0);
                String message = "Required parameter '" + paramName + "' is missing for \""
                        + className + "\" constructor";
                OperatorNode die = new OperatorNode("die",
                        new ListNode(List.of(new StringNode(message, 0)), 0), 0);
                OperatorNode selfToRelease = new OperatorNode("$", new IdentifierNode("self", 0), 0);
                OperatorNode undef = new OperatorNode("undef", null, 0);
                BinaryOperatorNode releasePartialObject = new BinaryOperatorNode(
                        "=", selfToRelease, undef, 0);
                body.elements.add(new IfNode("if", missing,
                        new BlockNode(new ArrayList<>(List.of(releasePartialObject, die)), 0), null, 0));
            }
            Node fieldInit = generateFieldInitialization(field);
            if (fieldInit != null) {
                body.elements.add(fieldInit);
            }
        }

        // Object::Pad BUILD blocks run after fields have been initialized.
        for (Node buildNode : buildNodes) {
            ListNode args = new ListNode(0);
            args.elements.add(new OperatorNode("$", new IdentifierNode("self", 0), 0));
            args.elements.add(new OperatorNode("@", new IdentifierNode("_", 0), 0));
            body.elements.add(new BinaryOperatorNode("->", buildNode, args, 0));
        }

        // Step 4: Run ADJUST blocks after field initialization
        // ADJUST blocks are anonymous subs that need to be called with $self
        // They run in the order they appear in the class
        for (Node adjustNode : adjustNodes) {
            if (adjustNode.getAnnotation("classAdjustRequiredParams") instanceof List<?> requiredParameters) {
                for (Object parameter : requiredParameters) {
                    String parameterName = (String) parameter;
                    OperatorNode argsVariable = new OperatorNode("$", new IdentifierNode("args", 0), 0);
                    HashLiteralNode parameterKey = new HashLiteralNode(
                            List.of(new StringNode(parameterName, 0)), 0);
                    OperatorNode parameterExists = new OperatorNode("exists",
                            new ListNode(List.of(new BinaryOperatorNode("{", argsVariable, parameterKey, 0)), 0), 0);
                    String message = "Required parameter '" + parameterName + "' is missing for "
                            + className + " constructor";
                    OperatorNode die = new OperatorNode("die",
                            new ListNode(List.of(new StringNode(message, 0)), 0), 0);
                    body.elements.add(new IfNode("if", new OperatorNode("!", parameterExists, 0),
                            new BlockNode(new ArrayList<>(List.of(die)), 0), null, 0));
                }
            }
            // Each ADJUST block is an anonymous sub that needs to be called with $self
            // Generate: $adjustSub->($self)

            // Create the argument list: ($self)
            ListNode args = new ListNode(0);
            args.elements.add(new OperatorNode("$", new IdentifierNode("self", 0), 0));
            if (adjustNode.getAnnotation("classAdjustParams") instanceof List<?>) {
                // ADJUST :params consumes named constructor arguments after
                // its implicit invocant.
                args.elements.add(new OperatorNode("%", new IdentifierNode("args", 0), 0));
            }

            // Create the call: $adjustSub->($self)
            BinaryOperatorNode adjustCall = new BinaryOperatorNode("->", adjustNode, args, 0);
            body.elements.add(adjustCall);
        }

        // Step 5: return $self;
        body.elements.add(new OperatorNode("return",
                new OperatorNode("$", new IdentifierNode("self", 0), 0), 0));
        
        /* COMMENTED OUT FOR DEBUGGING - Add back one by one
        // my $class = $_[0];  
        // Use $_[0] instead of shift to avoid bytecode verification issues
        ListNode myClassDecl = new ListNode(0);
        OperatorNode myClass = new OperatorNode("my", 
            new OperatorNode("$", new IdentifierNode("class", 0), 0), 0);
        myClassDecl.elements.add(myClass);
        // Create $_[0] access: $ _ [ 0 ]
        OperatorNode underscore = new OperatorNode("$", new IdentifierNode("_", 0), 0);
        List<Node> zeroList = new ArrayList<>();
        zeroList.add(new NumberNode("0", 0));
        ArrayLiteralNode indexZero = new ArrayLiteralNode(zeroList, 0);
        BinaryOperatorNode arrayAccess = new BinaryOperatorNode("[", underscore, indexZero, 0);
        BinaryOperatorNode classAssign = new BinaryOperatorNode("=", myClassDecl, arrayAccess, 0);
        body.elements.add(classAssign);
        
        // my %args = @_[1..$#_];  
        // Get remaining arguments (skip first which is class name)
        ListNode myArgsDecl = new ListNode(0);
        OperatorNode myArgs = new OperatorNode("my", 
            new OperatorNode("%", new IdentifierNode("args", 0), 0), 0);
        myArgsDecl.elements.add(myArgs);
        // For simplicity, just use @_ for now - it will include class name but that's ok
        BinaryOperatorNode argsAssign = new BinaryOperatorNode("=", myArgsDecl,
            new OperatorNode("@", new IdentifierNode("_", 0), 0), 0);
        body.elements.add(argsAssign);
        
        // my $self = bless {}, $class;
        ListNode mySelfDecl = new ListNode(0);
        OperatorNode mySelf = new OperatorNode("my", 
            new OperatorNode("$", new IdentifierNode("self", 0), 0), 0);
        mySelfDecl.elements.add(mySelf);
        
        ListNode blessArgs = new ListNode(0);
        ListNode emptyList = new ListNode(0);
        blessArgs.elements.add(new HashLiteralNode(emptyList.elements, 0)); // empty hash {}
        blessArgs.elements.add(new OperatorNode("$", new IdentifierNode("class", 0), 0));
        OperatorNode blessCall = new OperatorNode("bless", blessArgs, 0);
        
        BinaryOperatorNode selfAssign = new BinaryOperatorNode("=", mySelfDecl, blessCall, 0);
        body.elements.add(selfAssign);
        
        // Initialize fields
        for (OperatorNode field : fields) {
            Node fieldInit = generateFieldInitialization(field);
            if (fieldInit != null) {
                body.elements.add(fieldInit);
            }
        }
        
        // Run ADJUST blocks after field initialization
        // ADJUST blocks run in the order they appear in the class
        // Each block runs with $self available in scope
        for (BlockNode adjustBlock : adjustBlocks) {
            // Add all statements from the ADJUST block to the constructor
            body.elements.addAll(adjustBlock.elements);
        }
        
        // return $self;
        body.elements.add(new OperatorNode("return", 
            new OperatorNode("$", new IdentifierNode("self", 0), 0), 0));
        */

        // Create the subroutine node
        SubroutineNode constructor = new SubroutineNode(
                "new",      // name
                null,       // prototype
                null,       // attributes
                body,       // body
                false,      // isAnonymous
                0           // tokenIndex
        );
        constructor.setAnnotation("generatedClassConstructor", Boolean.TRUE);

        return constructor;
    }

    private static boolean isRequiredParameterField(OperatorNode field) {
        return field.getAnnotation("attr:param") != null
                && !field.getBooleanAnnotation("hasDefault");
    }

    /** Return the external constructor parameter name for a :param field. */
    static String parameterName(OperatorNode field) {
        String explicitName = (String) field.getAnnotation("attr:param");
        if (explicitName != null && !explicitName.isEmpty()) {
            return explicitName;
        }
        String fieldName = (String) field.getAnnotation("name");
        return fieldName.startsWith("_") ? fieldName.substring(1) : fieldName;
    }

    private static Node generateUnknownParameterValidation(String className) {
        java.util.Set<String> parameterNames = FieldRegistry.getParameterNamesInHierarchy(className);

        Node isKnownParameter = null;
        for (String parameterName : parameterNames) {
            OperatorNode parameterForComparison = new OperatorNode("$",
                    new IdentifierNode("constructorParameter", 0), 0);
            BinaryOperatorNode matchesName = new BinaryOperatorNode("eq",
                    parameterForComparison, new StringNode(parameterName, 0), 0);
            isKnownParameter = isKnownParameter == null
                    ? matchesName
                    : new BinaryOperatorNode("||", isKnownParameter, matchesName, 0);
        }
        Node isUnknownParameter = isKnownParameter == null
                ? new NumberNode("1", 0)
                : new OperatorNode("!", isKnownParameter, 0);
        OperatorNode errorParameter = new OperatorNode("$",
                new IdentifierNode("constructorParameter", 0), 0);
        Node errorMessage;
        if (FieldRegistry.hasStrictParameters(className)) {
            errorMessage = new BinaryOperatorNode(".",
                    new BinaryOperatorNode(".",
                            new StringNode("Unrecognised parameters for " + className
                                    + " constructor: '", 0), errorParameter, 0),
                    new StringNode("'", 0), 0);
        } else {
            errorMessage = new BinaryOperatorNode(".",
                    new StringNode("Unrecognized parameters for \"" + className
                            + "\" constructor: ", 0), errorParameter, 0);
        }
        OperatorNode throwError = new OperatorNode("die",
                new ListNode(List.of(errorMessage), 0), 0);
        IfNode rejectUnknown = new IfNode("if", isUnknownParameter,
                new BlockNode(new ArrayList<>(List.of(throwError)), 0), null, 0);
        For1Node validate = new For1Node(null, true,
                new OperatorNode("my", new OperatorNode("$",
                        new IdentifierNode("constructorParameter", 0), 0), 0),
                new OperatorNode("keys",
                        new OperatorNode("%", new IdentifierNode("args", 0), 0), 0),
                new BlockNode(new ArrayList<>(List.of(rejectUnknown)), 0), null, 0);
        return validate;
    }

    /**
     * Generate field initialization code for the constructor.
     */
    private static Node generateFieldInitialization(OperatorNode field) {
        String sigil = (String) field.getAnnotation("sigil");
        String name = (String) field.getAnnotation("name");
        String paramName = (String) field.getAnnotation("attr:param");
        boolean hasParam = paramName != null;
        if (hasParam) {
            paramName = parameterName(field);
        }
        boolean hasDefault = field.getBooleanAnnotation("hasDefault");
        String defaultOperator = (String) field.getAnnotation("defaultOperator"); // =, //=, or ||=
        Node defaultValue = field.operand; // The default value if hasDefault is true

        // Handle null default values - use undef if not specified
        if (hasDefault && defaultValue == null) {
            defaultValue = new OperatorNode("undef", null, 0);
        }

        // For array and hash fields, if the default is a ListNode (from qw()),
        // we need to wrap it in the appropriate literal node to create a reference
        if (hasDefault && defaultValue instanceof ListNode listNode) {
            if ("@".equals(sigil)) {
                // Wrap ListNode in ArrayLiteralNode to create arrayref
                defaultValue = new ArrayLiteralNode(listNode.elements, 0);
            } else if ("%".equals(sigil)) {
                // Wrap ListNode in HashLiteralNode to create hashref
                defaultValue = new HashLiteralNode(listNode.elements, 0);
            }
            // For scalar fields, keep the ListNode as-is (though this would be unusual)
        }

        // Aggregate fields are stored in the object as references, but their
        // initializer has normal list semantics.  A scalar expression such as
        // `field @four = $one` is therefore a one-element array, not the
        // scalar value to be used directly as an array reference.
        if (hasDefault && "@".equals(sigil) && !(defaultValue instanceof ArrayLiteralNode)) {
            defaultValue = new ArrayLiteralNode(List.of(defaultValue), 0);
        } else if (hasDefault && "%".equals(sigil) && !(defaultValue instanceof HashLiteralNode)) {
            defaultValue = new HashLiteralNode(List.of(defaultValue), 0);
        }

        // $self->{fieldname} = ...
        // Use the correct AST structure: $self -> HashLiteralNode([IdentifierNode])
        OperatorNode selfVar = new OperatorNode("$", new IdentifierNode("self", 0), 0);
        List<Node> keyList = new ArrayList<>();
        keyList.add(new StringNode(fieldStorageName(field), 0));
        HashLiteralNode hashSubscript = new HashLiteralNode(keyList, 0);
        BinaryOperatorNode selfField = new BinaryOperatorNode("->", selfVar, hashSubscript, 0);

        Node value;
        Node parameterAccess = null;
        if (hasParam) {
            // $args{paramname} // default_or_undef
            // Use correct structure: %args becomes $args in hash access
            OperatorNode argsVar = new OperatorNode("$", new IdentifierNode("args", 0), 0);
            List<Node> argKeyList = new ArrayList<>();
            argKeyList.add(new StringNode(paramName, 0));
            HashLiteralNode argHashSubscript = new HashLiteralNode(argKeyList, 0);
            BinaryOperatorNode argsAccess = new BinaryOperatorNode("{", argsVar, argHashSubscript, 0);
            parameterAccess = argsAccess;

            if (hasDefault) {
                // Handle different default operators:
                // = means always use default if param not provided
                // //= means use default only if param is undefined
                // ||= means use default only if param is false/empty
                if ("=".equals(defaultOperator)) {
                    // `=` defaults a missing parameter, but preserves an
                    // explicitly supplied undef. Defined-or cannot make that
                    // distinction, so test existence of the named hash entry.
                    OperatorNode exists = new OperatorNode("exists",
                            new ListNode(List.of(argsAccess), 0), 0);
                    value = new TernaryOperatorNode("?", exists, argsAccess, defaultValue, 0);
                } else if ("//=".equals(defaultOperator)) {
                    // The parameter hash entry may be an undef proxy. Resolve
                    // its definedness before assigning it to the object field.
                    value = new BinaryOperatorNode("//", argsAccess, defaultValue, 0);
                } else if ("||=".equals(defaultOperator)) {
                    value = new BinaryOperatorNode("||", argsAccess, defaultValue, 0);
                } else {
                    value = argsAccess;
                }
            } else if ("@".equals(sigil)) {
                // Array field without explicit default should default to []
                ListNode emptyList = new ListNode(0);
                Node emptyArray = new ArrayLiteralNode(emptyList.elements, 0);
                value = new BinaryOperatorNode("//", argsAccess, emptyArray, 0);
            } else if ("%".equals(sigil)) {
                // Hash field without explicit default should default to {}
                ListNode emptyList = new ListNode(0);
                Node emptyHash = new HashLiteralNode(emptyList.elements, 0);
                value = new BinaryOperatorNode("//", argsAccess, emptyHash, 0);
            } else {
                // Scalar fields can be undef if not provided
                value = argsAccess;
            }
        } else if (hasDefault) {
            value = defaultValue;
        } else {
            // Initialize to appropriate empty value based on sigil
            if ("@".equals(sigil)) {
                ListNode emptyList = new ListNode(0);
                value = new ArrayLiteralNode(emptyList.elements, 0); // []
            } else if ("%".equals(sigil)) {
                ListNode emptyList = new ListNode(0);
                value = new HashLiteralNode(emptyList.elements, 0); // {}
            } else {
                value = new OperatorNode("undef", null, 0);
            }
        }

        // Handle different assignment operators for field initialization
        if (hasParam && hasDefault && "||=".equals(defaultOperator)) {
            // Preserve ||= as an lvalue operation.  Its argument may be a
            // hash-entry proxy whose truth value must be resolved after it is
            // installed in the object field.
            List<Node> statements = new ArrayList<>();
            BinaryOperatorNode parameterAssignment = new BinaryOperatorNode("=", selfField, parameterAccess, 0);
            parameterAssignment.setAnnotation("fieldInitializer", true);
            statements.add(parameterAssignment);
            BinaryOperatorNode initialization = new BinaryOperatorNode("||=", selfField, defaultValue, 0);
            initialization.setAnnotation("fieldInitializer", true);
            statements.add(initialization);
            BlockNode initializationBlock = new BlockNode(statements, 0);
            initializationBlock.setAnnotation("fieldInitializer", true);
            return initializationBlock;
        } else if (hasDefault && "//=".equals(defaultOperator) && !hasParam) {
            // For non-parameter fields: $self->{field} //= default
            BinaryOperatorNode initialization = new BinaryOperatorNode("//=", selfField, defaultValue, 0);
            initialization.setAnnotation("fieldInitializer", true);
            return initialization;
        } else if (hasDefault && "||=".equals(defaultOperator)) {
            // For ||= operator: $self->{field} ||= default
            // This assigns the default only if the field is false/empty
            BinaryOperatorNode initialization = new BinaryOperatorNode("||=", selfField, defaultValue, 0);
            initialization.setAnnotation("fieldInitializer", true);
            return initialization;
        } else {
            // Standard assignment: $self->{field} = value
            BinaryOperatorNode initialization = new BinaryOperatorNode("=", selfField, value, 0);
            initialization.setAnnotation("fieldInitializer", true);
            return initialization;
        }
    }

    /**
     * Generate a reader method for a field.
     */
    private static SubroutineNode generateReaderMethod(OperatorNode field, String className, Parser parser) {
        String name = (String) field.getAnnotation("name");
        String sigil = (String) field.getAnnotation("sigil");
        String readerName = (String) field.getAnnotation("attr:reader");
        if (readerName == null || readerName.isEmpty()) {
            readerName = defaultAccessorName(name);
        }

        // Create method body
        List<Node> bodyElements = new ArrayList<>();
        BlockNode body = new BlockNode(bodyElements, 0);

        body.elements.add(accessorArityCheck(parser, className + "::" + readerName, 1));

        // $_[0]->{fieldname}
        // Correct structure: BinaryOperatorNode("[", $_, ArrayLiteralNode([0]))
        OperatorNode underscore = new OperatorNode("$", new IdentifierNode("_", 0), 0);
        List<Node> zeroList = new ArrayList<>();
        zeroList.add(new NumberNode("0", 0));
        ArrayLiteralNode indexZero = new ArrayLiteralNode(zeroList, 0);
        BinaryOperatorNode arg0 = new BinaryOperatorNode("[", underscore, indexZero, 0);

        // Now create the hash subscript
        List<Node> keyList = new ArrayList<>();
        keyList.add(new StringNode(fieldStorageName(field), 0));
        HashLiteralNode hashSubscript = new HashLiteralNode(keyList, 0);
        BinaryOperatorNode fieldAccess = new BinaryOperatorNode("->", arg0, hashSubscript, 0);

        // Array and hash fields are stored as aggregates.  A reader exposes the
        // field with its declared sigil, so list/scalar context sees the
        // aggregate rather than the implementation reference.
        body.elements.add(("@".equals(sigil) || "%".equals(sigil))
                ? new OperatorNode(sigil, fieldAccess, 0) : fieldAccess);

        // Create the subroutine node
        SubroutineNode reader = new SubroutineNode(
                readerName, // name
                null,       // prototype
                null,       // attributes
                body,       // body
                false,      // isAnonymous
                0           // tokenIndex
        );

        return reader;
    }

    /**
     * Transform a method to inject implicit $self and field aliases.
     * This modifies the method in place.
     */
    private static void transformMethod(SubroutineNode method, List<OperatorNode> fields) {
        if (method.block == null || !(method.block instanceof BlockNode methodBody)) {
            return;
        }

        methodBody.setAnnotation("isClassMethod", true);

        if (method.getBooleanAnnotation("methodSelfInjected")) {
            return;
        }

        if (methodBody.elements.isEmpty()) {
            return;
        }

        // Insert "my $self = shift;" at the beginning of the method
        ListNode mySelfDecl = new ListNode(0);
        OperatorNode mySelf = new OperatorNode("my",
                new OperatorNode("$", new IdentifierNode("self", 0), 0), 0);
        mySelfDecl.elements.add(mySelf);
        // shift @_ explicitly to avoid null operand
        OperatorNode shiftOp = new OperatorNode("shift",
                new OperatorNode("@", new IdentifierNode("_", 0), 0), 0);
        BinaryOperatorNode selfAssign = new BinaryOperatorNode("=", mySelfDecl, shiftOp, 0);

        methodBody.elements.addFirst(selfAssign);

        // NOTE: Field variables are NOT automatically available in methods
        // Fields must be accessed explicitly using $self->{fieldname}
        // Automatic field variable injection would break lexical scoping
        // (e.g., if a method declares "my $x", it shouldn't refer to field $x)

        // If the method has a signature, add parameter declarations after $self = shift
        ListNode signatureAST = (ListNode) method.getAnnotation("signatureAST");
        if (signatureAST != null && !signatureAST.elements.isEmpty()) {
            // The signature AST contains parameter declarations like my ($w, $h) = @_;
            // Insert them after the $self assignment (at position 1)
            int insertPos = 1;
            for (Node sigElement : signatureAST.elements) {
                methodBody.elements.add(insertPos++, sigElement);
            }
        }

        // TODO: Transform field access within the method body
        // This would require walking the AST and converting $fieldname to $self->{fieldname}
        // For now, methods will need to use explicit $self->{fieldname} syntax
    }

    // Removed evaluateGeneratedSubroutine - no longer needed
    // We now use SubroutineParser.handleNamedSub directly which is much simpler
    // and ensures generated methods go through the exact same path as regular named subroutines


    /**
     * Generate a writer (setter) method for a field.
     * The setter returns $self to allow method chaining.
     */
    private static SubroutineNode generateWriterMethod(OperatorNode field, String className, Parser parser) {
        String name = (String) field.getAnnotation("name");
        String writerName = (String) field.getAnnotation("attr:writer");
        if (writerName == null || writerName.isEmpty()) {
            writerName = "set_" + defaultAccessorName(name);
        }

        // Create method body: $_[0]->{fieldname} = $_[1]; return $_[0]
        List<Node> bodyElements = new ArrayList<>();
        BlockNode body = new BlockNode(bodyElements, 0);

        body.elements.add(accessorArityCheck(parser, className + "::" + writerName, 2));

        // $_[0]->{fieldname} = $_[1]
        // First create $_[0]
        OperatorNode underscore = new OperatorNode("$", new IdentifierNode("_", 0), 0);
        List<Node> zeroList = new ArrayList<>();
        zeroList.add(new NumberNode("0", 0));
        ArrayLiteralNode indexZero = new ArrayLiteralNode(zeroList, 0);
        BinaryOperatorNode arg0 = new BinaryOperatorNode("[", underscore, indexZero, 0);

        // Create hash subscript for field
        List<Node> keyList = new ArrayList<>();
        keyList.add(new StringNode(fieldStorageName(field), 0));
        HashLiteralNode hashSubscript = new HashLiteralNode(keyList, 0);
        BinaryOperatorNode fieldAccess = new BinaryOperatorNode("->", arg0, hashSubscript, 0);

        // Create $_[1] for the value
        List<Node> oneList = new ArrayList<>();
        oneList.add(new NumberNode("1", 0));
        ArrayLiteralNode indexOne = new ArrayLiteralNode(oneList, 0);
        BinaryOperatorNode arg1 = new BinaryOperatorNode("[",
                new OperatorNode("$", new IdentifierNode("_", 0), 0), indexOne, 0);

        // Create assignment: $_[0]->{fieldname} = $_[1]
        BinaryOperatorNode assignment = new BinaryOperatorNode("=", fieldAccess, arg1, 0);
        body.elements.add(assignment);

        // Add return $_[0] for method chaining
        // Create a new $_[0] reference for the return statement
        OperatorNode returnUnderscore = new OperatorNode("$", new IdentifierNode("_", 0), 0);
        List<Node> returnZeroList = new ArrayList<>();
        returnZeroList.add(new NumberNode("0", 0));
        ArrayLiteralNode returnIndexZero = new ArrayLiteralNode(returnZeroList, 0);
        BinaryOperatorNode returnArg0 = new BinaryOperatorNode("[", returnUnderscore, returnIndexZero, 0);
        body.elements.add(returnArg0);

        // Create the subroutine node
        SubroutineNode writer = new SubroutineNode(
                writerName, // name
                null,       // prototype
                null,       // attributes
                body,       // body
                false,      // isAnonymous
                0           // tokenIndex
        );

        return writer;
    }

    /** Generate Object::Pad's combined reader/writer accessor for a scalar field. */
    private static SubroutineNode generateCombinedAccessorMethod(
            OperatorNode field, String className, Parser parser, String accessorName) {
        String name = (String) field.getAnnotation("name");
        BlockNode body = new BlockNode(new ArrayList<>(), 0);

        // A combined accessor accepts zero or one value argument.
        Node count = new OperatorNode("scalar", ParserNodeUtils.atUnderscore(parser), 0);
        Node tooMany = new BinaryOperatorNode(">", count, new NumberNode("2", 0), 0);
        Node got = new OperatorNode("scalar", ParserNodeUtils.atUnderscore(parser), 0);
        Node message = new BinaryOperatorNode(".",
                new BinaryOperatorNode(".",
                        new StringNode("Too many arguments for subroutine '" + className + "::" + accessorName
                                + "' (got ", 0), got, 0),
                new StringNode("; expected 0 or 1)", 0), 0);
        Node fail = OperatorParser.dieWarnNode(parser, "die", new ListNode(List.of(message), 0), 0);
        body.elements.add(new BinaryOperatorNode("&&", tooMany, fail, 0));

        Node self = new BinaryOperatorNode("[", ParserNodeUtils.atUnderscore(parser),
                new ArrayLiteralNode(List.of(new NumberNode("0", 0)), 0), 0);
        Node fieldAccess = new BinaryOperatorNode("->", self,
                new HashLiteralNode(List.of(new StringNode(fieldStorageName(field), 0)), 0), 0);
        Node value = new BinaryOperatorNode("[", ParserNodeUtils.atUnderscore(parser),
                new ArrayLiteralNode(List.of(new NumberNode("1", 0)), 0), 0);
        Node hasValue = new BinaryOperatorNode(">", new OperatorNode("scalar",
                ParserNodeUtils.atUnderscore(parser), 0), new NumberNode("1", 0), 0);
        body.elements.add(new BinaryOperatorNode("&&", hasValue,
                new BinaryOperatorNode("=", fieldAccess, value, 0), 0));

        Node returnSelf = new BinaryOperatorNode("[", ParserNodeUtils.atUnderscore(parser),
                new ArrayLiteralNode(List.of(new NumberNode("0", 0)), 0), 0);
        Node returnField = new BinaryOperatorNode("->", returnSelf,
                new HashLiteralNode(List.of(new StringNode(fieldStorageName(field), 0)), 0), 0);
        body.elements.add(returnField);
        return new SubroutineNode(accessorName, null, null, body, false, 0);
    }

    private static SubroutineNode generateStructValuesConstructor(
            List<OperatorNode> fields, String className, Parser parser) {
        BlockNode body = new BlockNode(new ArrayList<>(), 0);
        List<Node> args = new ArrayList<>();
        for (int i = 0; i < fields.size(); i++) {
            String fieldName = (String) fields.get(i).getAnnotation("name");
            args.add(new StringNode(fieldName, 0));
            Node allArgs = new OperatorNode("@", new IdentifierNode("_", 0), 0);
            Node valueIndex = new BinaryOperatorNode("[", allArgs,
                    new ArrayLiteralNode(List.of(new NumberNode(Integer.toString(i + 1), 0)), 0), 0);
            args.add(valueIndex);
        }
        Node classInvocant = new BinaryOperatorNode("[",
                new OperatorNode("@", new IdentifierNode("_", 0), 0),
                new ArrayLiteralNode(List.of(new NumberNode("0", 0)), 0), 0);
        Node newCall = new BinaryOperatorNode("(",
                new OperatorNode("&", new IdentifierNode("new", 0), 0),
                new ListNode(args, 0), 0);
        Node methodCall = new BinaryOperatorNode("->", classInvocant, newCall, 0);
        body.elements.add(new OperatorNode("return", methodCall, 0));
        return new SubroutineNode("new_values", null, null, body, false, 0);
    }

    private static Node accessorArityCheck(Parser parser, String name, int expected) {
        Node count = new OperatorNode("scalar", ParserNodeUtils.atUnderscore(parser), 0);
        Node tooFew = new BinaryOperatorNode(">=", count,
                new NumberNode(Integer.toString(expected), 0), 0);
        Node tooMany = new BinaryOperatorNode("<=", count,
                new NumberNode(Integer.toString(expected), 0), 0);
        Node got = new OperatorNode("scalar", ParserNodeUtils.atUnderscore(parser), 0);
        Node tooFewMessage = new BinaryOperatorNode(".",
                new BinaryOperatorNode(".",
                        new BinaryOperatorNode(".",
                                new StringNode("Too few arguments for subroutine '" + name + "' (got ", 0),
                                got, 0),
                        new StringNode("; expected " + expected + ")", 0), 0),
                new StringNode("", 0), 0);
        Node tooManyMessage = new BinaryOperatorNode(".",
                new BinaryOperatorNode(".",
                        new BinaryOperatorNode(".",
                                new StringNode("Too many arguments for subroutine '" + name + "' (got ", 0),
                                got, 0),
                        new StringNode("; expected " + expected + ")", 0), 0),
                new StringNode("", 0), 0);
        Node failFew = OperatorParser.dieWarnNode(parser, "die",
                new ListNode(List.of(tooFewMessage), 0), 0);
        Node failMany = OperatorParser.dieWarnNode(parser, "die",
                new ListNode(List.of(tooManyMessage), 0), 0);
        return new ListNode(List.of(
                new BinaryOperatorNode("||", tooFew, failFew, 0),
                new BinaryOperatorNode("||", tooMany, failMany, 0)), 0);
    }

    private static String defaultAccessorName(String fieldName) {
        return fieldName.startsWith("_") ? fieldName.substring(1) : fieldName;
    }

    /**
     * Generate @ISA array assignment for inheritance.
     * Creates: @ClassName::ISA = ('ParentClass');
     */
    private static Node generateIsaAssignment(String className, List<String> parentClasses) {
        // Create @ClassName::ISA
        OperatorNode isaArray = new OperatorNode("@",
                new IdentifierNode(className + "::ISA", 0), 0);

        // Create a list with the base class followed by composed roles.
        List<Node> parentList = new ArrayList<>();
        for (String parentClass : parentClasses) {
            parentList.add(new StringNode(parentClass, 0));
        }
        ListNode parentListNode = new ListNode(parentList, 0);

        // Create assignment: @ISA = ('ParentClass')
        return new BinaryOperatorNode("=", isaArray, parentListNode, 0);
    }

    /** Seal a class's inheritance list after its generated {@code :isa} assignment. */
    private static Node generateReadonlyIsa(String className) {
        OperatorNode isaArray = new OperatorNode("@",
                new IdentifierNode(className + "::ISA", 0), 0);
        OperatorNode isaReference = new OperatorNode("\\", isaArray, 0);
        ListNode args = new ListNode(0);
        args.elements.add(isaReference);
        args.elements.add(new NumberNode("1", 0));
        OperatorNode call = new OperatorNode("&",
                new IdentifierNode("Internals::SvREADONLY", 0), 0);
        return new BinaryOperatorNode("(", call, args, 0);
    }

    /**
     * Helper method to extract field name from a field OperatorNode.
     */
    private static String getFieldName(OperatorNode field) {
        return (String) field.getAnnotation("name");
    }

    private static String fieldStorageName(OperatorNode field) {
        return FieldRegistry.fieldStorageName(
                (String) field.getAnnotation("ownerClass"),
                (String) field.getAnnotation("sigil"),
                getFieldName(field));
    }

    private static boolean isBuildArgsMethod(String name) {
        return "BUILDARGS".equals(name) || (name != null && name.endsWith("::BUILDARGS"));
    }

    /**
     * Pre-declare the constructor for a class.
     * This is equivalent to "sub new;" in Perl - it registers the subroutine
     * in the global namespace before it's actually defined, making it visible
     * to the parser when parsing method calls like Class->new().
     *
     * @param className The name of the class
     */
    private static void predeclareConstructor(String className) {
        // Create the fully qualified constructor name
        String fullName = className + "::new";

        // Get or create the code reference in the global namespace
        // This registers the constructor even before it's generated
        RuntimeScalar codeRef = GlobalVariable.getGlobalCodeRef(fullName);

        // Initialize as a code reference if needed
        if (codeRef.value == null) {
            RuntimeCode code = new RuntimeCode("new", null);
            code.packageName = className;
            code.subName = "new";
            // No prototype for constructors - they accept any arguments
            code.prototype = null;
            codeRef.set(new RuntimeScalar(code));
        }
    }
}
