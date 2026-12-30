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
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.DependencyResolutionRequiredException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.project.MavenProject;
import org.eclipse.jdt.core.JavaCore;

record ProjectEnvironment(List<Path> sourceFolders, List<Path> classpath, Charset encoding, String sourceLevel) {

	static ProjectEnvironment create(MavenProject project, String sourceLevel, String encoding)
			throws DependencyResolutionRequiredException, IOException, MojoFailureException {

		List<Path> sourceFolders = getProjectSourceFolders(project);

		Path output = Path.of(project.getBuild().getOutputDirectory()).toAbsolutePath().normalize();
		List<Path> classpath = project.getCompileClasspathElements().stream().map(Path::of)
				.filter(path -> !path.toAbsolutePath().normalize().equals(output)).distinct().toList();

		project.getArtifacts().stream().map(Artifact::getFile);

		String level = sourceLevel != null && !sourceLevel.isBlank() ? sourceLevel
				: project.getProperties().getProperty("maven.compiler.release");
		if (level == null || level.isBlank()) {
			level = project.getProperties().getProperty("maven.compiler.source");
		}
		if (level == null || level.isBlank()) {
			level = sourceLevelFromJdt(project.getBasedir().toPath());
		}
		if (level == null) {
			level = Integer.toString(Runtime.version().feature());
		}
		Charset charset = encoding == null || encoding.isBlank() ? StandardCharsets.UTF_8 : Charset.forName(encoding);
		return new ProjectEnvironment(sourceFolders, classpath, charset, level);
	}

	private static List<Path> getProjectSourceFolders(MavenProject project) throws IOException {
		List<String> sourceFolders = project.getCompileSourceRoots();
		Path basedir = project.getBasedir().toPath();
		if ("eclipse-plugin".equals(project.getPackaging())) {
			Properties properties = loadProperties(basedir.resolve("build.properties"));
			String mainSources = properties.getProperty("source..");
			if (mainSources != null && !mainSources.isBlank()) {
				sourceFolders = List.of(mainSources.split(","));
			}
		}
		return sourceFolders.stream().map(String::trim).map(basedir::resolve).map(Path::normalize).distinct().sorted()
				.toList();
	}

	private static String sourceLevelFromJdt(Path basedir) throws IOException {
		Properties settings = loadProperties(basedir.resolve(".settings", "org.eclipse.jdt.core.prefs"));
		String level = settings.getProperty(JavaCore.COMPILER_SOURCE);
		return level == null || level.isBlank() ? null : level;
	}

	private static Properties loadProperties(Path file) throws IOException {
		Properties properties = new Properties();
		try (InputStream input = Files.newInputStream(file)) {
			properties.load(input);
		} catch (NoSuchFileException _) { // Ignore absent file
		}
		return properties;
	}
}
