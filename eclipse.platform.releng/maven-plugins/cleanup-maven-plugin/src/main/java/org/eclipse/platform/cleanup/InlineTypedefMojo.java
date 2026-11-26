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
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import javax.inject.Inject;

import org.apache.maven.artifact.DependencyResolutionRequiredException;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugin.logging.Log;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;

/**
 * Replaces specified typedef subclasses with their renamed source superclasses
 * and updates Java references in the plugin's source roots.
 */
@Mojo(name = "inline-typedefs", defaultPhase = LifecyclePhase.PROCESS_SOURCES, requiresDependencyResolution = ResolutionScope.COMPILE)
public class InlineTypedefMojo extends AbstractMojo {

	/** Fully qualified names of the typedef subclasses to inline. */
	@Parameter(property = "clean.types", required = true)
	private final List<String> types = new ArrayList<>();

	/**
	 * Java source level; defaults to Maven's compiler release/source properties,
	 * JDT project settings, or the running JDK.
	 */
	@Parameter(property = "clean.sourceLevel")
	private String sourceLevel;

	/** Source encoding used for parsing and rewriting. */
	@Parameter(property = "clean.encoding", defaultValue = "${project.build.sourceEncoding}")
	private String encoding;

	@Inject
	private MavenProject project;

	@Override
	public void execute() throws MojoExecutionException, MojoFailureException {
		if (types == null || types.isEmpty()) {
			throw new MojoFailureException("Configure at least one fully qualified typedef subclass in types.");
		}
		try {
			ProjectEnvironment environment = ProjectEnvironment.create(project, sourceLevel, encoding);
			List<String> uniqueTypes = types.stream().filter(Objects::nonNull).filter(t -> !t.isBlank()) //
					.distinct().toList();
			TypedefInliner.Result result = new TypedefInliner(environment, uniqueTypes).inline();

			Log log = getLog();
			result.renames().forEach(change -> log.info("Inlined " + change));
			result.changedFiles().forEach(file -> log.info("Updated " + file));
			log.info(
					"Inlined: " + result.renames().size() + " typedefs in " + result.changedFiles().size() + " files.");
		} catch (DependencyResolutionRequiredException | IOException | IllegalArgumentException e) {
			throw new MojoExecutionException("Cannot inline typedefs: " + e.getMessage(), e);
		}
	}
}
