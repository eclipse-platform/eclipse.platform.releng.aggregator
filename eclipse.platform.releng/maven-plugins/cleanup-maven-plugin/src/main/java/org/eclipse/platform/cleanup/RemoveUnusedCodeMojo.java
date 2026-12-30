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

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;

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
 * Removes code elements not referenced from any other Java element within the
 * same project.
 */
@Mojo(name = "remove-unused-code", defaultPhase = LifecyclePhase.PROCESS_SOURCES, requiresDependencyResolution = ResolutionScope.COMPILE)
public class RemoveUnusedCodeMojo extends AbstractMojo {

	/** Folder to clean, as a project-relative path or an absolute path. */
	@Parameter(property = "clean.sourceFolder", required = true)
	private File sourceFolder;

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
		try {
			ProjectEnvironment environment = ProjectEnvironment.create(project, sourceLevel, encoding);
			Path base = project.getBasedir().toPath().toRealPath();
			Path target = sourceFolder.toPath();
			if (!target.isAbsolute()) {
				target = base.resolve(target);
			}
			target = target.toRealPath();

			Log log = getLog();
			log.info("Cleaned source folder: " + target);
			SourceCleaner cleaner = new SourceCleaner(environment, target);
			SourceCleaner.Result result = cleaner.removeUnusedCode();
			for (String declaration : result.removedDeclarations()) {
				log.info("Removed " + declaration);
			}
			log.info("Cleaned: " + result.removedDeclarations().size() + " declarations in " + result.changedFiles()
			+ " files.");
		} catch (DependencyResolutionRequiredException | IOException | IllegalArgumentException e) {
			throw new MojoExecutionException("Cannot clean plugin sources: " + e.getMessage(), e);
		}
	}
}
