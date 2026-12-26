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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.stream.Collectors;

import org.eclipse.jdt.core.dom.ASTNode;
import org.eclipse.jdt.core.dom.ASTVisitor;
import org.eclipse.jdt.core.dom.AbstractTypeDeclaration;
import org.eclipse.jdt.core.dom.AnnotationTypeMemberDeclaration;
import org.eclipse.jdt.core.dom.ClassInstanceCreation;
import org.eclipse.jdt.core.dom.CompilationUnit;
import org.eclipse.jdt.core.dom.ConstructorInvocation;
import org.eclipse.jdt.core.dom.CreationReference;
import org.eclipse.jdt.core.dom.EnumConstantDeclaration;
import org.eclipse.jdt.core.dom.FieldDeclaration;
import org.eclipse.jdt.core.dom.IBinding;
import org.eclipse.jdt.core.dom.IMethodBinding;
import org.eclipse.jdt.core.dom.ITypeBinding;
import org.eclipse.jdt.core.dom.IVariableBinding;
import org.eclipse.jdt.core.dom.ImportDeclaration;
import org.eclipse.jdt.core.dom.Javadoc;
import org.eclipse.jdt.core.dom.MethodDeclaration;
import org.eclipse.jdt.core.dom.Modifier;
import org.eclipse.jdt.core.dom.SimpleName;
import org.eclipse.jdt.core.dom.SuperConstructorInvocation;
import org.eclipse.jdt.core.dom.VariableDeclarationFragment;
import org.eclipse.jdt.core.dom.rewrite.ASTRewrite;

final class SourceCleaner {

	record Result(List<String> removedDeclarations, int changedFiles) {
	}

	private record Declaration(ASTNode node, IBinding binding, Path file) {

		String name() {
			if (binding instanceof ITypeBinding type) {
				return type.getQualifiedName();
			}
			if (binding instanceof IMethodBinding method) {
				return method.getDeclaringClass().getQualifiedName() + "#" + method.getName() + "("
						+ Arrays.stream(method.getParameterTypes()).map(ITypeBinding::getQualifiedName)
						.collect(Collectors.joining(", "))
						+ ")";
			}
			IVariableBinding field = (IVariableBinding) binding;
			return field.getDeclaringClass().getQualifiedName() + "#" + field.getName();
		}
	}

	private final JavaSources sources;
	private final Path target;
	private final Map<Path, CompilationUnit> units = new LinkedHashMap<>();
	private final Map<ASTNode, Declaration> declarations = new IdentityHashMap<>();
	private final Map<String, Declaration> bindings = new LinkedHashMap<>();

	SourceCleaner(ProjectEnvironment environment, Path target) throws IOException {
		sources = new JavaSources(environment, false);
		this.target = target.toRealPath();
		if (sources.sourceFolders.stream().noneMatch(this.target::startsWith)) {
			throw new IOException("Selected folder is not within a project source root: " + target);
		}
	}

	Result removeUnusedCode() throws IOException {
		units.putAll(sources.parse());
		indexDeclarations();
		Set<Declaration> live = reachableDeclarations();
		Map<Path, String> changes = new LinkedHashMap<>();
		List<String> removed = new ArrayList<>();
		for (Entry<Path, CompilationUnit> entry : units.entrySet()) {
			Path file = entry.getKey();
			CompilationUnit unit = entry.getValue();
			if (!isTarget(file)) {
				continue;
			}
			ASTRewrite rewrite = ASTRewrite.create(unit.getAST());
			Set<ASTNode> dead = Collections.newSetFromMap(new IdentityHashMap<>());
			declarations.values().stream().filter(d -> d.file.equals(file) && !live.contains(d))
			.forEach(d -> dead.add(d.node));
			for (Declaration declaration : bindings.values()) {
				if (dead.contains(declaration.node)) {
					removed.add(declaration.name());
					if (!hasDeadAncestor(declaration.node, dead)) {
						remove(rewrite, declaration.node, dead);
					}
				}
			}
			boolean removedImport = false;
			for (Object value : unit.imports()) {
				ImportDeclaration imported = (ImportDeclaration) value;
				Declaration declaration = find(imported.resolveBinding());
				if (declaration != null && !live.contains(declaration)
						&& !hasLiveOverload(imported.resolveBinding(), live)) {
					rewrite.remove(imported, null);
					removedImport = true;
				}
			}
			if (dead.isEmpty() && !removedImport) {
				continue;
			}
			boolean hasTypes = unit.types().stream().anyMatch(type -> !dead.contains(type));
			changes.put(file, hasTypes || unit.types().isEmpty() ? sources.rewrite(file, rewrite) : null);
		}
		sources.apply(changes);
		return new Result(removed.stream().sorted().toList(), changes.size());
	}

	private void indexDeclarations() throws IOException {
		units.forEach((path, unit) -> {
			unit.accept(new ASTVisitor() {
				@Override
				public boolean preVisit2(ASTNode node) {
					if (node instanceof AbstractTypeDeclaration type && isMember(type)) {
						add(type, type.resolveBinding(), path);
					} else if (node instanceof MethodDeclaration method && isMember(method)) {
						add(method, method.resolveBinding(), path);
					} else if (node instanceof AnnotationTypeMemberDeclaration member) {
						add(member, member.resolveBinding(), path);
					} else if (node instanceof VariableDeclarationFragment field
							&& field.getParent() instanceof FieldDeclaration && isMember(field.getParent())) {
						add(field, field.resolveBinding(), path);
					} else if (node instanceof EnumConstantDeclaration constant) {
						add(constant, constant.resolveVariable(), path);
					}
					return true;
				}
			});

		});
		if (declarations.values().stream().anyMatch(d -> d.binding() == null || d.binding().isRecovered())) {
			throw new IllegalStateException("Unresolved declaration bindings; no sources were modified.");
		}
		Set<String> found = new HashSet<>();
		for (Declaration declaration : bindings.values()) {
			if (declaration.binding() instanceof ITypeBinding type) {
				found.add(type.getQualifiedName());
			}
		}
	}

	private static boolean isMember(ASTNode node) {
		if (node.getParent() instanceof CompilationUnit) {
			return true;
		}
		return node.getParent() instanceof AbstractTypeDeclaration && isMember(node.getParent());
	}

	private void add(ASTNode node, IBinding binding, Path file) {
		Declaration declaration = new Declaration(node, binding, file);
		declarations.put(node, declaration);
		if (binding != null && !binding.isRecovered()) {
			bindings.put(key(binding), declaration);
		}
	}

	private Set<Declaration> reachableDeclarations() {
		Queue<Declaration> queue = new ArrayDeque<>();
		Map<Declaration, List<Declaration>> structuralDependencies = new HashMap<>();
		for (Declaration declaration : bindings.values()) {
			Declaration owner = owner(declaration.node);
			boolean required = declaration.node instanceof EnumConstantDeclaration
					|| declaration.node instanceof AnnotationTypeMemberDeclaration;
			if (declaration.node instanceof MethodDeclaration method && owner != null) {
				IMethodBinding binding = (IMethodBinding) declaration.binding();
				List<IMethodBinding> inherited = overriddenMethods(binding);
				inherited.stream().map(this::find).filter(Objects::nonNull).forEach(
						base -> structuralDependencies.computeIfAbsent(declaration, _ -> new ArrayList<>()).add(base));
				required = method.isConstructor() || Modifier.isAbstract(binding.getModifiers())
						|| !inherited.isEmpty();
			}
			if (owner != null && required) {
				structuralDependencies.computeIfAbsent(owner, _ -> new ArrayList<>()).add(declaration);
			}
			if (!isTarget(declaration.file)) {
				queue.add(declaration);
			}
		}
		for (CompilationUnit unit : units.values()) {
			if (unit.types().isEmpty()) {
				unit.accept(new ASTVisitor() {
					@Override
					public boolean visit(SimpleName name) {
						Declaration dependency = find(name.resolveBinding());
						if (dependency != null) {
							queue.add(dependency);
						}
						return true;
					}
				});
			}
		}
		units.forEach((path, unit) -> {
			if (!isTarget(path)) {
				for (Object value : unit.imports()) {
					Declaration dependency = find(((ImportDeclaration) value).resolveBinding());
					if (dependency != null) {
						queue.add(dependency);
					}
				}
			}
		});
		Set<Declaration> live = new LinkedHashSet<>();
		while (!queue.isEmpty()) {
			Declaration next = queue.remove();
			if (!live.add(next)) {
				continue;
			}
			Declaration owner = owner(next.node);
			if (owner != null) {
				queue.add(owner);
			}
			queue.addAll(structuralDependencies.getOrDefault(next, List.of()));
			scan(next, next.node, queue);
			if (next.node instanceof VariableDeclarationFragment field) {
				FieldDeclaration parent = (FieldDeclaration) field.getParent();
				scan(next, parent.getType(), queue);
				for (Object modifier : parent.modifiers()) {
					scan(next, (ASTNode) modifier, queue);
				}
			}
		}
		return live;
	}

	private boolean isTarget(Path file) {
		return file.startsWith(target);
	}

	private Declaration owner(ASTNode node) {
		for (ASTNode parent = node.getParent(); parent != null; parent = parent.getParent()) {
			Declaration declaration = declarations.get(parent);
			if (declaration != null) {
				return declaration;
			}
		}
		return null;
	}

	private void scan(Declaration declaration, ASTNode subtree, Queue<Declaration> queue) {
		subtree.accept(new ASTVisitor() {
			@Override
			public boolean preVisit2(ASTNode node) {
				return node == declaration.node || (!declarations.containsKey(node)
						&& (!(node instanceof FieldDeclaration) || !isMember(node)));
			}

			@Override
			public boolean visit(Javadoc node) {
				return false;
			}

			@Override
			public boolean visit(SimpleName node) {
				if (!node.isDeclaration()) {
					reference(node.resolveBinding());
				}
				return true;
			}

			@Override
			public boolean visit(ClassInstanceCreation node) {
				reference(node.resolveConstructorBinding());
				return true;
			}

			@Override
			public boolean visit(ConstructorInvocation node) {
				reference(node.resolveConstructorBinding());
				return true;
			}

			@Override
			public boolean visit(SuperConstructorInvocation node) {
				reference(node.resolveConstructorBinding());
				return true;
			}

			@Override
			public boolean visit(CreationReference node) {
				reference(node.resolveMethodBinding());
				return true;
			}

			private void reference(IBinding binding) {
				Declaration dependency = find(binding);
				if (dependency != null) {
					queue.add(dependency);
				}
			}
		});
	}

	private static List<IMethodBinding> overriddenMethods(IMethodBinding method) {
		List<IMethodBinding> result = new ArrayList<>();
		ITypeBinding type = method.getDeclaringClass();
		ArrayDeque<ITypeBinding> pending = new ArrayDeque<>();
		if (type.getSuperclass() != null) {
			pending.add(type.getSuperclass());
		}
		pending.addAll(List.of(type.getInterfaces()));
		Set<String> seen = new HashSet<>();
		while (!pending.isEmpty()) {
			ITypeBinding parent = pending.removeFirst();
			if (!seen.add(parent.getKey())) {
				continue;
			}
			for (IMethodBinding inherited : parent.getDeclaredMethods()) {
				if (method.overrides(inherited)) {
					result.add(inherited);
				}
			}
			if (parent.getSuperclass() != null) {
				pending.add(parent.getSuperclass());
			}
			pending.addAll(List.of(parent.getInterfaces()));
		}
		return result;
	}

	private boolean hasLiveOverload(IBinding binding, Set<Declaration> live) {
		if (!(binding instanceof IMethodBinding method)) {
			return false;
		}
		return live.stream()
				.anyMatch(declaration -> declaration.binding instanceof IMethodBinding candidate
						&& candidate.getName().equals(method.getName())
						&& candidate.getDeclaringClass().isEqualTo(method.getDeclaringClass()));
	}

	private Declaration find(IBinding binding) {
		if (binding == null) {
			return null;
		}
		Declaration declaration = bindings.get(key(binding));
		if (declaration == null && binding instanceof IMethodBinding method) {
			// Implicit constructors and record accessors have no source declaration of
			// their own.
			declaration = bindings.get(key(method.getDeclaringClass()));
		}
		return declaration;
	}

	private static String key(IBinding binding) {
		if (binding instanceof ITypeBinding type) {
			return type.getTypeDeclaration().getKey();
		}
		if (binding instanceof IMethodBinding method) {
			return method.getMethodDeclaration().getKey();
		}
		if (binding instanceof IVariableBinding field) {
			return field.getVariableDeclaration().getKey();
		}
		return binding.getKey();
	}

	private static boolean hasDeadAncestor(ASTNode node, Set<ASTNode> dead) {
		for (ASTNode parent = node.getParent(); parent != null; parent = parent.getParent()) {
			if (dead.contains(parent)) {
				return true;
			}
		}
		return false;
	}

	private static void remove(ASTRewrite rewrite, ASTNode node, Set<ASTNode> dead) {
		if (node instanceof VariableDeclarationFragment && node.getParent() instanceof FieldDeclaration field) {
			if (field.fragments().stream().allMatch(dead::contains)) {
				if (node == field.fragments().get(0)) {
					rewrite.remove(field, null);
				}
			} else {
				rewrite.remove(node, null);
			}
		} else {
			rewrite.remove(node, null);
		}
	}
}
