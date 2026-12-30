/*******************************************************************************
 * Copyright (c) 2025, 2026 Hannes Wellmann and others.
 *
 * This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License 2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Contributors:
 *     Hannes Wellmann - initial API and implementation
 *******************************************************************************/

import groovy.json.JsonOutput

@groovy.transform.Field
def boolean _UTILS_IS_DRY_RUN = true

def setDryRun(boolean isDryRun) {
	_UTILS_IS_DRY_RUN = isDryRun
}

def Map<String, String> matchPattern(String stringName, String string, List<String> patterns, List<Closure> handlers = null) {
	for (int i = 0; i < patterns.size(); i++) {
		def matcher = (string =~ patterns[i])
		if (matcher.matches()) {
			def groups = matcher.pattern().namedGroups().keySet().collectEntries{ name -> [name, matcher.group(name)]}
			if (handlers != null) {
				handlers[i].call(groups)
			}
			return groups
		}
	}
	throw new Exception("${stringName}, ${string}, did not match expected pattern(s).")
}

def matchBuildIdentifier(String dropID, Closure iBuildHandler, Closure sBuildHandler) {
	return matchPattern('dropID', dropID, [
		/(?<type>[I])(?<date>\d{8})-(?<time>\d{4})/,
		/(?<type>[SR])-(?<label>(?<major>\d+)\.(?<minor>\d+)(\.(?<service>\d+))?(?<checkpoint>(M|RC)\d+[a-z]?)?)-(?<date>\d{8})(?<time>\d{4})/,
	], [
		{ iBuild -> Objects.requireNonNull(iBuildHandler, "I-build ID not supported: ${dropID}").call(iBuild)},
		{ sBuild -> Objects.requireNonNull(sBuildHandler, "S/R-build ID not supported: ${dropID}").call(sBuild)},
	])
}

@NonCPS
def String stableBuildGitTag(Map<String, String> id) {
	def service = id.service ?: '0'
	return "${id.type}${id.major}_${id.minor}${(id.checkpoint || service != '0') ? ('_' + service) : ''}${id.checkpoint ? ('_' + id.checkpoint) : ''}"
}

def stableBuildGitTag(CharSequence dropID) {
	return stableBuildGitTag(matchBuildIdentifier(dropID, null, { }))
}

@NonCPS
def assignEnvVariable(String name, String value) {
	value = value?.trim()
	env[name] = value
	println("${name}=${value}")
}

@NonCPS
def parseDate(String dateString) {
	return java.time.LocalDate.parse(dateString.trim()) // expects format 'yyyy-MM-dd'
}

// --- local file modifications ---

def replaceAllInFile(String filePath, Map<String,String> replacements) {
	def content = readFile(filePath)
	for (entry in replacements) {
		def newContent = content.replaceAll(entry.key, entry.value)
		if (newContent == content && !(content =~ entry.key)) { // pattern matches, but the replacement is equal to the current content
			error("Pattern not found in file '${filePath}': ${entry.key}")
		}
		content = newContent
	}
	writeFile(file:filePath, text: content)
}

def modifyJSON(String jsonFilePath, Closure transformation) {
	def json = readJSON(file: jsonFilePath)
	transformation.call(json)
	writeJSON(jsonFilePath, json)
}

def writeJSON(String jsonFilePath, def json) {
	// This leads to prettier results than using the writeJSON() step, even with the pretty parameter set.
	writeFile(file: jsonFilePath, text: JsonOutput.prettyPrint(JsonOutput.toJson(json)).replace('    ','\t'), encoding :'UTF-8')
}

def prepareGPGSigning(String client = '') {
	def gpgHome = "${WORKSPACE}/tools/gpg/${client}"
	withCredentials([ file(credentialsId: 'secret-subkeys-releng.asc', variable: 'KEYRING') ]) {
		sh """#!/bin/bash -xe
			# Import gpg keys into a clean gpg-homedir
			rm -rf "${gpgHome}"
			mkdir -p "${gpgHome}"
			gpg --homedir "${gpgHome}" --batch --import "\${KEYRING}"
		"""
	}
	return gpgHome
}

def pgpSignFile(String filePath, String client = '', String gpgHome = null) {
	if (!gpgHome) {
		gpgHome = prepareGPGSigning(client)
	}
	withCredentials([ string(credentialsId: 'secret-subkeys-releng.asc-passphrase', variable: 'KEYRING_PASSPHRASE') ]) {
		sh """
			gpg --homedir "${gpgHome}" --batch \
				--detach-sign --armor --pinentry-mode loopback --passphrase-fd 0 \
				--output ${filePath}.asc ${filePath} <<< "\${KEYRING_PASSPHRASE}"
		"""
	}
}

// --- website generation ---

def copyStaticWebsiteFiles(String gitRoot, String website) {
	sh """#!/bin/bash -xe
		cp -r ${gitRoot}/sites/websites/${website}/. .
		
		# Copy the share files into this the current stite to make each site self-contained
		cp ${gitRoot}/sites/websites/page.css .
		cp ${gitRoot}/sites/websites/page.js .
		# Replace references to shared java-script/css files to contained files
		find . -type f -name "*.html" -exec sed --in-place \
			--expression='s|../../page.js">|page.js">|g' \
			--expression='s|../../page.css" />|page.css" />|g' \
			{} +
	"""
}

def redirectionPage(String redirectionTarget, String title, String targetName = null) {
	return """\
	<!DOCTYPE html>
	<html lang="en">
	<head>
		<title>${title}</title>
		<meta http-equiv="refresh" content="0; url=${redirectionTarget}">
	</head>
	<body>
		Redirection to <a href="${redirectionTarget}">${targetName ?: title}</a>.
	</body>
	</html>
	""".stripIndent()
}

// --- git operations ---

def runHereAndForEachGitSubmodule(Closure task) {
	task.call()
	forEachGitSubmodule(task)
}

def forEachGitSubmodule(Closure task) {
	def submodulePaths = sh(script: "git submodule --quiet foreach 'echo \$sm_path'", returnStdout: true).trim().split('\\s+')
	for (submodulePath in submodulePaths) {
		dir("${submodulePath}") {
			task.call(submodulePath)
		}
	}
}

/** Returns the main development branch of each submodule, as configured in the .gitmodules file, keyed by the submodule's path. */
def Map<String, String> gitSubmoduleBranches() {
	def submoduleBranches = sh(script: '''git submodule --quiet foreach 'branch=$(git config --file "${toplevel}/.gitmodules" "submodule.${name}.branch") && echo "${sm_path} ${branch}"' ''', returnStdout: true)
	return parseSubmoduleBranches(submoduleBranches)
}

@NonCPS
def Map<String, String> parseSubmoduleBranches(String list) {
	return list.trim().readLines().collectEntries{ line ->
		def pathAndBranch = line.trim().split('\\s+')
		return [pathAndBranch[0], pathAndBranch[1]]
	}
}

def listChangedGitRepositoryURLs(String fromTag, String toTag) {
	// Diff the relative path's of each sub-module from within the aggregator (not from within each submodule)
	// to avoid the need to clone each submodule in full depth (just to test if something changed, not necessarily what changed)
	def gitReposChanged = sh(script: """
		echoURLOfChangedRepository() {
			if ! git diff ${fromTag}..${toTag} --quiet \$1; then
				pushd "\$1" > /dev/null
				git config remote.origin.url
				popd > /dev/null
			fi
		}
		echoURLOfChangedRepository
		for submodulePath in \$(git submodule foreach --quiet 'echo \$sm_path'); do
			echoURLOfChangedRepository \$submodulePath
		done
	""", returnStdout: true).split('\\s+')
	return gitReposChanged.collect{ url ->
		return url.endsWith('.git') ? url.substring(0, url.length() - 4) : url
	}
}

def gitCommitAllExcludingSubmodules(String commitMessage) {
	withEnv(["COMMIT_MESSAGE=${commitMessage}"]) {
		sh '''
			#Commit all changes, except for the updated sub-modules here
			git add --all
			git restore --staged $(git submodule foreach --quiet 'echo $sm_path')
			git commit --message "${COMMIT_MESSAGE}"
		'''
	}
}

def gitPushBranch(String localBranch, String remoteTargetBranch, boolean force = false) {
	gitPush("${localBranch}:refs/heads/${remoteTargetBranch}", force)
}

def gitPushTag(String tagName, boolean force = false) {
	gitPush("tag ${tagName}", force)
}

private void gitPush(String refSpec, boolean force) {
	def dryRunOption = _UTILS_IS_DRY_RUN ? '--dry-run' : ''
	def forceOption = force ? '--force' : ''
	sshagent(['github-bot-ssh']) {
		sh """#!/bin/bash -xe
			# Switch to SSH, if the configured URL uses HTTPS (we can only push with SSH)
			pushURL=\$(git config remote.origin.url | sed --expression 's|https://github.com/|git@github.com:|')
			git push ${dryRunOption} ${forceOption} "\${pushURL}" ${refSpec}
		"""
	}
}

// --- remote file system operations ---

def Map<String, String> loadBuildDropProperties(String buildId) {
	def properties = sh(script: "curl --fail https://download.eclipse.org/eclipse/downloads/drops4/${buildId}/buildproperties.properties", returnStdout: true)
	return readProperties(text: properties)
}

def List<String> listBuildDropDirectoriesOnRemote(String remoteDirectory, String dropNamePattern = "*", int major = 0, int minor = 0, int service = 0) {
	def versionFilter = major == 0 ? '' :"""\
		| xargs grep -l 'STREAMMinor *= *\\"\\?${minor}\\"\\?\$' \
		| xargs grep -l 'STREAMMajor *= *\\"\\?${major}\\"\\?\$' \
		| xargs grep -l 'STREAMService *= *\\"\\?${service}\\"\\?\$' \
	""".trim()
	def result = sh(script: """ssh genie.releng@projects-storage.eclipse.org "cd ${remoteDirectory} && \
		find -maxdepth 2 -type f -path './${dropNamePattern}/buildproperties.properties' \
		${versionFilter} | xargs dirname | sort -u"
	""", returnStdout: true)
	return parsePathList(result)
}

def List<String> listDirectoriesOnRemote(String remoteDirectory, String dirNamePattern = "*") {
	def result = sh(script: "ssh genie.releng@projects-storage.eclipse.org 'cd ${remoteDirectory} && ls -d ${dirNamePattern}'", returnStdout: true)
	return parsePathList(result)
}

@NonCPS
def List<String> parsePathList(String list) {
	list = list.trim()
	return list.isEmpty() ? [] : list.split('\\s+').collect{ d ->
		d.substring(d.startsWith('./') ? 2 : 0, d.length() - (d.endsWith('/') ? 1 : 0))
	}.sort()
}

private void removeDropsOnRemote(String remoteDirectory, List<String> drops) {
	def paths = drops.collect{ r -> "${remoteDirectory}/${r}"}.join(' ')
	// The main portion of the script is executed on the storage server
	// References to locally defined variables required double escaping,
	// they are escaped for Groovy and the string in the script as they are to be interpreted at the target server.
	// In general this section is very fragile! Only change with great caution and extensive testing!
	sh """ssh genie.releng@projects-storage.eclipse.org "
		for dropDir in ${paths}; do
			if [ ! -d \\"\\\${dropDir}\\" ]; then
				echo \\"Skip not existing directory: \\\${dropDir}\\"
			elif [ -f \\"\\\${dropDir}/buildKeep\\" ]; then
				echo \\"Keep drop marked to be kept: \\\${dropDir}\\"
			else
				echo \\"Remove directory \\\${dropDir}\\"
				${ _UTILS_IS_DRY_RUN ? 'echo __' : ''}rm -rf \\"\\\${dropDir}\\"
			fi
		done "
	"""
}

// --- tool installation ---

def getTemurinJDK(int version, String os, String arch, String releaseType = 'ga') {
	if (os == 'linux' && arch == 'x86_64' && releaseType == 'ga') {
		return tool(type: 'jdk', name: "temurin-jdk${version}-latest")
	}
	def jdkPath = "${WORKSPACE}/tools/jdk-${version}"
	if (fileExists("${jdkPath}")) {
		return "${jdkPath}/" + sh(script: "ls ${jdkPath}", returnStdout: true).strip()
	}
	return downloadTemurinJDK(version, os, arch, releaseType)
}

def downloadTemurinJDK(int version, String os, String arch, String releaseType='ga') {
	// Translate os/arch names that are different in the Adoptium API
	if (arch == 'x86_64') {
		arch = 'x64'
	}
	if (os == 'macosx') {
		os = 'mac'
	} else if (os == 'win32') {
		os = 'windows'
	}
	return installDownloadableTool("jdk-${version}", "https://api.adoptium.net/v3/binary/latest/${version}/${releaseType}/${os}/${arch}/jdk/hotspot/normal/eclipse") + (os == 'mac' ? '/Contents/Home' : '')
}

def installDownloadableTool(String toolType, String url) {
	dir("${WORKSPACE}/tools/${toolType}") {
		deleteDir()
		def scriptText = "curl --fail --location ${url} | ${ isUnix() ? 'tar' : 'C:\\Windows\\System32\\tar.exe'} -xzf -"
		if (isUnix()) {
			sh scriptText
		} else { // Windows 10 and later has a tar.exe that can handle zip files (even read from std-in)
			bat scriptText
		}
		def subDirs = sh(script: 'ls', returnStdout: true).strip().split('\\s+')
		if (subDirs.length != 1) {
			error "Not exactly one subfolder in ${pwd()}: ${subDirs}"
		}
		return "${pwd()}/${subDirs[0]}"
	}
}

// --- RelEng  ---

@NonCPS
def releaseEvents() {
	return [ 
		M1: 'Milestone 1',
		M2: 'Milestone 2',
		M3: 'Milestone 3',
		RC1: 'Release Candidate 1',
		RC2: 'Release Candidate 2',
		GA: 'Release',
	]
}

def readReleaseDates(String simRelName) {
	def simRelDatesRaw = sh(script: "curl --fail https://raw.githubusercontent.com/eclipse-simrel/.github/refs/heads/main/wiki/SimRel/${simRelName}_dates.json", returnStdout: true)
	def simRelDates = readJSON(text: simRelDatesRaw)
	return releaseEvents().collectEntries{ name, _ ->
		def date = parseDate(simRelDates[name]).minusDays(name == 'GA' ? 0 : 7) // All Eclipse-TLPs have offset -7 days
		return [name, date]
	}
}

def sendEmail(String subject, String message) {
	emailext(subject: subject, body: ("""\
		Hello everyone,
		
		""".stripIndent() + message.stripIndent() + """\
		
		
		Best regards,
		
		The Eclipse contributors
		""".stripIndent()), mimeType: 'text/plain', from:'genie.releng@eclipse.org',
		to: "platform-releng-dev@eclipse.org eclipse-dev@eclipse.org platform-dev@eclipse.org equinox-dev@eclipse.org jdt-dev@eclipse.org pde-dev@eclipse.org")
}

return this
