/*******************************************************************************
 * Copyright (c) 2026 Eclipse contributors and others.
 *
 * This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License 2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *******************************************************************************/
package org.eclipse.platform.cleanup;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.stream.Stream;

import org.eclipse.jdt.core.dom.ASTNode;
import org.eclipse.jdt.core.dom.ASTVisitor;
import org.eclipse.jdt.core.dom.CompilationUnit;
import org.eclipse.jdt.core.dom.IBinding;
import org.eclipse.jdt.core.dom.IMethodBinding;
import org.eclipse.jdt.core.dom.ITypeBinding;
import org.eclipse.jdt.core.dom.IVariableBinding;
import org.eclipse.jdt.core.dom.ImportDeclaration;
import org.eclipse.jdt.core.dom.Javadoc;
import org.eclipse.jdt.core.dom.MethodDeclaration;
import org.eclipse.jdt.core.dom.Modifier;
import org.eclipse.jdt.core.dom.SimpleName;
import org.eclipse.jdt.core.dom.TypeDeclaration;
import org.eclipse.jdt.core.dom.rewrite.ASTRewrite;
import org.eclipse.jdt.core.dom.rewrite.ListRewrite;

final class TypedefInliner {

	record Result(List<String> renames, Set<Path> changedFiles) {
	}

	private record TypeSource(Path file, TypeDeclaration declaration) {
	}

	private record TypeDef(TypeSource subclass, TypeSource superclass) {
	}

	private final JavaSources javaSources;
	private final Set<String> requested;
	private final Map<Path, CompilationUnit> units = new LinkedHashMap<>();

	TypedefInliner(ProjectEnvironment environment, List<String> types) throws IOException {
		requested = new LinkedHashSet<>(types);
		javaSources = new JavaSources(environment, true);
	}

	Result inline() throws IOException {
		units.putAll(javaSources.parse());
		Map<String, TypeSource> types = new LinkedHashMap<>();
		units.forEach((file, unit) -> {
			for (Object item : unit.types()) {
				if (item instanceof TypeDeclaration type && type.resolveBinding() != null) {
					types.put(type.resolveBinding().getQualifiedName(), new TypeSource(file, type));
				}
			}
		});
		Map<String, TypeDef> typeDefs = new LinkedHashMap<>();
		Map<Path, TypeDef> superclasses = new LinkedHashMap<>();
		List<String> renames = new ArrayList<>();
		Set<Path> participating = new HashSet<>();
		for (String name : requested) {
			TypeSource subclass = types.get(name);
			if (subclass == null) {
				throw new IllegalStateException("Typedef subclass not found: " + name);
			}
			ITypeBinding baseBinding = subclass.declaration().resolveBinding().getSuperclass();
			TypeSource superclass = baseBinding == null ? null
					: types.get(baseBinding.getTypeDeclaration().getQualifiedName());
			if (superclass == null) {
				throw new IllegalStateException("Superclass must be a source class in this plugin: " + name);
			}
			assertIsTypeDef(subclass, superclass);
			if (!participating.add(subclass.file()) || !participating.add(superclass.file())) {
				throw new IllegalStateException("Typedefs cannot share or overlap source classes: " + name);
			}
			TypeDef typeDef = new TypeDef(subclass, superclass);
			typeDefs.put(baseBinding.getTypeDeclaration().getKey(), typeDef);
			superclasses.put(superclass.file(), typeDef);
			renames.add(baseBinding.getQualifiedName() + " -> " + name);
		}

		Map<Path, String> changes = new LinkedHashMap<>();
		for (Entry<Path, CompilationUnit> entry : units.entrySet()) {
			Path file = entry.getKey();
			TypeDef ownTypeDef = superclasses.get(file);
			if (participating.contains(file) && ownTypeDef == null) {
				continue;
			}
			CompilationUnit unit = entry.getValue();
			ASTRewrite rewrite = ASTRewrite.create(unit.getAST());
			boolean[] changed = { false };
			unit.accept(new ASTVisitor(true) {
				@Override
				public boolean visit(Javadoc node) {
					return ownTypeDef == null || node.getParent() != ownTypeDef.superclass().declaration();
				}

				@Override
				public boolean visit(SimpleName node) {
					String replacement = replacement(node, typeDefs);
					if (replacement != null) {
						rewrite.replace(node, unit.getAST().newSimpleName(replacement), null);
						changed[0] = true;
					}
					return true;
				}
			});
			if (ownTypeDef != null) {
				TypeSource subclass = ownTypeDef.subclass();
				TypeDeclaration base = ownTypeDef.superclass().declaration();
				Javadoc doc = subclass.declaration().getJavadoc();
				String text = doc == null ? null : rewriteText(subclass.file(), doc, typeDefs);
				rewrite.set(base, TypeDeclaration.JAVADOC_PROPERTY,
						text == null ? null : rewrite.createStringPlaceholder(text, ASTNode.JAVADOC), null);
				if (doc != null) {
					copyDocumentationImports(subclass, file, unit, rewrite, typeDefs);
				}
				changes.put(subclass.file(), javaSources.rewrite(file, rewrite));
				changes.put(file, null);
			} else if (changed[0]) {
				changes.put(file, javaSources.rewrite(file, rewrite));
			}
		}
		javaSources.apply(changes);
		return new Result(List.copyOf(renames), Set.copyOf(changes.keySet()));
	}

	private static String replacement(SimpleName node, Map<String, TypeDef> typeDefs) {
		IBinding binding = node.resolveBinding();
		ITypeBinding type = binding instanceof ITypeBinding t ? t
				: binding instanceof IMethodBinding method && method.isConstructor() ? method.getDeclaringClass()
						: null;
		TypeDef typeDef = type == null ? null : typeDefs.get(type.getTypeDeclaration().getKey());
		return typeDef != null
				&& node.getIdentifier().equals(typeDef.superclass().declaration().getName().getIdentifier())
				? typeDef.subclass().declaration().getName().getIdentifier()
						: null;
	}

	private static final Comparator<ASTNode> DESCENDING_START_POSITION = Comparator
			.comparingInt(ASTNode::getStartPosition).reversed();

	private String rewriteText(Path file, ASTNode root, Map<String, TypeDef> typeDefs) {
		List<SimpleName> names = new ArrayList<>();
		root.accept(new ASTVisitor(true) {
			@Override
			public boolean visit(SimpleName node) {
				if (replacement(node, typeDefs) != null) {
					names.add(node);
				}
				return true;
			}
		});
		StringBuilder text = new StringBuilder(javaSources.sources.get(file).substring(root.getStartPosition(),
				root.getStartPosition() + root.getLength()));
		names.sort(DESCENDING_START_POSITION);
		for (SimpleName name : names) {
			int start = name.getStartPosition() - root.getStartPosition();
			text.replace(start, start + name.getLength(), replacement(name, typeDefs));
		}
		return text.toString();
	}

	private void copyDocumentationImports(TypeSource subclass, Path destinationFile, CompilationUnit destination,
			ASTRewrite rewrite, Map<String, TypeDef> typeDefs) {
		Set<String> names = new HashSet<>();
		Set<String> packages = new HashSet<>();
		Set<String> owners = new HashSet<>();
		subclass.declaration().getJavadoc().accept(new ASTVisitor(true) {
			@Override
			public boolean visit(SimpleName name) {
				names.add(name.getIdentifier());
				IBinding binding = name.resolveBinding();
				ITypeBinding type = binding instanceof ITypeBinding t ? t
						: binding instanceof IMethodBinding method ? method.getDeclaringClass()
								: binding instanceof IVariableBinding variable ? variable.getDeclaringClass() : null;
				if (type != null) {
					type = type.getTypeDeclaration();
					owners.add(type.getQualifiedName());
					if (type.getPackage() != null) {
						packages.add(type.getPackage().getName());
					}
				}
				return true;
			}
		});
		Set<String> existing = new HashSet<>();
		for (Object item : destination.imports()) {
			existing.add(rewriteText(destinationFile, (ImportDeclaration) item, typeDefs).trim());
		}
		ListRewrite imports = rewrite.getListRewrite(destination, CompilationUnit.IMPORTS_PROPERTY);
		for (Object item : units.get(subclass.file()).imports()) {
			ImportDeclaration declaration = (ImportDeclaration) item;
			String name = declaration.getName().getFullyQualifiedName();
			boolean used = declaration.isOnDemand() ? (declaration.isStatic() ? owners : packages).contains(name)
					: names.contains(name.substring(name.lastIndexOf('.') + 1));
			String text = rewriteText(subclass.file(), declaration, typeDefs);
			if (used && existing.add(text.trim())) {
				imports.insertLast(rewrite.createStringPlaceholder(text, ASTNode.IMPORT_DECLARATION), null);
			}
		}
	}

	private void assertIsTypeDef(TypeSource child, TypeSource parent) {
		TypeDeclaration sub = child.declaration();
		TypeDeclaration base = parent.declaration();
		String name = sub.resolveBinding().getQualifiedName();
		if (sub.isInterface() || base.isInterface() || sub.getSuperclassType() == null
				|| sub.getSuperclassType().isParameterizedType() || !sub.superInterfaceTypes().isEmpty()
				|| !sub.typeParameters().isEmpty() || !base.typeParameters().isEmpty()
				|| !sub.modifiers().stream().allMatch(Modifier.class::isInstance)
				|| sub.getModifiers() != base.getModifiers()
				|| !sub.resolveBinding().getPackage().getName().equals(base.resolveBinding().getPackage().getName())
				|| units.get(child.file()).types().size() != 1 || units.get(parent.file()).types().size() != 1
				|| !child.file().getFileName().toString().equals(sub.getName().getIdentifier() + ".java")
				|| !parent.file().getFileName().toString().equals(base.getName().getIdentifier() + ".java")) {
			throw new IllegalArgumentException(
					"Typedef and superclass must be standalone top-level non-generic classes in the same package with matching modifiers; subclass annotations and interfaces are unsupported: "
							+ name);
		}
		for (Object member : sub.bodyDeclarations()) {
			if (!(member instanceof MethodDeclaration constructor) || !constructor.isConstructor()
					|| !constructor.parameters().isEmpty() || !constructor.thrownExceptionTypes().isEmpty()
					|| !constructor.typeParameters().isEmpty()
					|| !constructor.modifiers().stream().allMatch(Modifier.class::isInstance)
					|| constructor.getBody() == null || !constructor.getBody().statements().isEmpty()) {
				throw new IllegalArgumentException(
						"Typedef subclass contains behavior that cannot be discarded: " + name);
			}
		}
		List<IMethodBinding> childConstructors = Stream.of(sub.resolveBinding().getDeclaredMethods())
				.filter(IMethodBinding::isConstructor).toList();
		List<IMethodBinding> parentConstructors = Stream.of(base.resolveBinding().getDeclaredMethods())
				.filter(IMethodBinding::isConstructor).toList();
		if (childConstructors.size() != 1 || parentConstructors.size() != 1
				|| parentConstructors.getFirst().getParameterTypes().length != 0
				|| childConstructors.getFirst().getModifiers() != parentConstructors.getFirst().getModifiers()
				|| parentConstructors.getFirst().getExceptionTypes().length != 0) {
			throw new IllegalArgumentException(
					"Typedef and superclass must have matching no-argument constructors: " + name);
		}
	}
}
