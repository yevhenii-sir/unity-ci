// Release pipeline for Unity projects on Jenkins: the counterpart of
// .github/workflows/release.yml, running the same scripts and the same RunPod builder.
//
// A project's Jenkinsfile (Build > CI Setup writes it):
//
//     @Library('unity-ci@v1') _
//     unityRelease(platforms: ['android', 'ios'])
//
// Release: bumps the version (X.Y.Z -> code X*1000000 + Y*1000 + Z), commits it, tags
// vX.Y.Z and builds that tag. Android goes to the GitHub Release of the tag and to Google
// Play; iOS is exported on RunPod and archived, signed and uploaded on a Mac agent.
// Debug (Android only): an APK of the current version, tagged vX.Y.Z-debug.N, as a prerelease.
//
// Options (all optional):
//   platforms    ['android'], ['ios'] or both (default ['android'])
//   label        agents for the version and RunPod stages (default 'unity-ci')
//   macLabel     agents for the iOS archive and upload (default 'macos')
//   credentials  credential ids to override, see CREDENTIALS
//   githubRepo   owner/name, when the job's remote is not a github.com URL
//   unityCiRepo  where the scripts come from (default this repo on GitHub)
//   unityCiRef   the scripts' ref (default the version this library was loaded at)
//
// Builds start only by hand (Build with Parameters): branch indexing, pushes and the first
// run, which only registers the parameters, end as NOT_BUILT and release nothing.

import groovy.transform.Field

// Secret text credentials except github. ASC_KEY_P8 as is or base64, IOS_DIST_P12 base64.
@Field static final Map CREDENTIALS = [
    github            : 'github',                // username + token (contents: write); also the job's checkout
    runpod            : 'runpod-api-key',
    ascKeyId          : 'asc-key-id',
    ascIssuerId       : 'asc-issuer-id',
    ascKeyP8          : 'asc-key-p8',
    iosDistP12        : 'ios-dist-p12',
    iosDistP12Password: 'ios-dist-p12-password',
]
@Field static final String LIBRARY = 'unity-ci'
@Field static final String UNITY_CI_REPO = 'https://github.com/yevhenii-sir/unity-ci.git'

def call(Map args = [:]) {
    List platforms = args.platforms ?: ['android']
    List platformChoices = platforms.size() > 1 ? platforms + ['both'] : platforms
    String buildLabel = args.label ?: 'unity-ci'
    String macLabel = args.macLabel ?: 'macos'
    Map creds = CREDENTIALS + (args.credentials ?: [:])

    pipeline {
        agent none
        options {
            disableConcurrentBuilds()
            skipDefaultCheckout()
            timestamps()
            buildDiscarder(logRotator(numToKeepStr: '50'))
        }
        parameters {
            choice(name: 'PLATFORM', choices: platformChoices, description: 'Platform')
            choice(name: 'CONFIG', choices: ['Release', 'Debug'], description: 'Build (Debug is Android only)')
            choice(name: 'BUMP', choices: ['patch', 'minor', 'major'], description: 'Version bump (Release)')
            string(name: 'VERSION', defaultValue: '', description: 'Exact version X.Y.Z, overrides the bump (Release)')
            booleanParam(name: 'PLAY_UPLOAD', defaultValue: true, description: 'Upload to Google Play (Android Release)')
            choice(name: 'TRACK', choices: ['internal', 'alpha', 'beta', 'production'], description: 'Play track')
            choice(name: 'STATUS', choices: ['draft', 'completed'], description: 'Play release status')
            booleanParam(name: 'DRY_RUN', defaultValue: false,
                description: 'Commit and tag in the workspace only, push nothing, build nothing')
        }
        stages {
            stage('Start') {
                steps {
                    script { start() }
                }
            }

            stage('Version') {
                when { beforeAgent true; expression { env.UNITY_CI_RUN == 'true' } }
                agent { label buildLabel }
                steps {
                    script { version(args, creds) }
                }
            }

            stage('Build') {
                when { beforeAgent true; expression { env.UNITY_CI_RUN == 'true' } }
                parallel {
                    stage('Android') {
                        when { beforeAgent true; expression { params.PLATFORM != 'ios' } }
                        agent { label buildLabel }
                        options { timeout(time: 150, unit: 'MINUTES') }
                        steps {
                            script {
                                runpodBuild(args, creds, 'android', [
                                    "BUILD_CONFIG=${params.CONFIG}",
                                    "PLAY_UPLOAD=${params.PLAY_UPLOAD}",
                                    "PLAY_TRACK=${params.TRACK}",
                                    "PLAY_STATUS=${params.STATUS}",
                                ])
                            }
                        }
                    }

                    stage('iOS') {
                        when { beforeAgent true; expression { params.PLATFORM != 'android' && params.CONFIG == 'Release' } }
                        stages {
                            stage('iOS export') {
                                agent { label buildLabel }
                                options { timeout(time: 150, unit: 'MINUTES') }
                                steps {
                                    script {
                                        // Unique per build, so re-uploading a version never repeats a build number.
                                        runpodBuild(args, creds, 'ios',
                                            ["IOS_BUILD_NUMBER=${env.VERSION_CODE}.${env.BUILD_NUMBER}"])
                                    }
                                }
                            }
                            stage('iOS upload') {
                                when { beforeAgent true; expression { !params.DRY_RUN } }
                                agent { label macLabel }
                                options { timeout(time: 90, unit: 'MINUTES') }
                                steps {
                                    script { iosUpload(args, creds) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// Lets only hand-started builds with parameters through.
void start() {
    if (!currentBuild.getBuildCauses('hudson.model.Cause$UserIdCause')) {
        echo 'Releases start only by hand (Build with Parameters); nothing to do'
        currentBuild.result = 'NOT_BUILT'
    } else if (currentBuild.rawBuild.getAction(hudson.model.ParametersAction) == null) {
        echo 'The parameters are registered now; start the release with Build with Parameters'
        currentBuild.result = 'NOT_BUILT'
    } else {
        env.UNITY_CI_RUN = 'true'
        currentBuild.description = "${params.CONFIG} ${params.PLATFORM} ${params.VERSION ?: params.BUMP}" +
            (params.DRY_RUN ? ' (dry run)' : '')
    }
}

void version(Map args, Map creds) {
    // Only the settings are needed here; the builder clones the tag.
    def git = checkout([$class: 'GitSCM',
        branches: scm.branches,
        userRemoteConfigs: scm.userRemoteConfigs,
        extensions: [
            [$class: 'SparseCheckoutPaths', sparseCheckoutPaths: [[path: 'ProjectSettings/'], [path: '.github/']]],
            [$class: 'LocalBranch', localBranch: '**'],
        ]])
    String branch = env.BRANCH_NAME ?: git.GIT_BRANCH.replaceFirst('^origin/', '')
    env.GITHUB_REPOSITORY = args.githubRepo ?: githubRepo(git.GIT_URL)
    stash name: 'unity-ci-project', includes: '.github/unity-ci.json'
    scripts(args)

    String outputs = "${pwd(tmp: true)}/outputs"
    sh "rm -f '${outputs}'"
    withEnv(["GITHUB_OUTPUT=${outputs}"]) {
        sh 'python3 .unity-ci/scripts/project.py .github/unity-ci.json "$PLATFORM" "$CONFIG"'
        if (params.CONFIG == 'Release') {
            sh 'python3 .unity-ci/scripts/set_version.py --version "$VERSION" --bump "$BUMP"'
        } else {
            sh 'python3 .unity-ci/scripts/set_version.py --current'
        }
    }
    Map out = keyValues(readFile(outputs))
    env.TEAM_ID = out.team_id ?: ''
    env.VERSION_CODE = out.code
    env.UNITY_VERSION = sh(returnStdout: true,
        script: "sed -n 's/^m_EditorVersion: //p' ProjectSettings/ProjectVersion.txt").trim()
    env.RELEASE_TAG = params.CONFIG == 'Release' ? "v${out.version}" : "v${out.version}-debug.${env.BUILD_NUMBER}"
    currentBuild.displayName = "#${env.BUILD_NUMBER} ${env.RELEASE_TAG}"

    withEnv(["CHANGED=${out.changed}", "MESSAGE=Release ${out.version} (${out.code})", "BRANCH=${branch}",
             "REMOTE=https://github.com/${env.GITHUB_REPOSITORY}.git"]) {
        sh '''
            git config user.name "Jenkins"
            git config user.email "jenkins@users.noreply.github.com"
            if [ "$CHANGED" = true ]; then git commit -qam "$MESSAGE"; fi
        '''
        if (params.DRY_RUN) {
            sh '''
                git tag -f "$RELEASE_TAG"
                echo "Dry run: committed and tagged $RELEASE_TAG here, pushed nothing"
                git log --oneline --decorate -2
            '''
            return
        }
        github(creds) {
            sh '''
                if [ "$CHANGED" = true ]; then git push "$REMOTE" "HEAD:refs/heads/$BRANCH"; fi
                if git ls-remote --exit-code --tags "$REMOTE" "refs/tags/$RELEASE_TAG" > /dev/null; then
                    echo "Tag $RELEASE_TAG already exists, rebuilding it"
                else
                    # -f: the workspace may keep a tag from an earlier dry run.
                    git tag -f "$RELEASE_TAG"
                    git push "$REMOTE" "refs/tags/$RELEASE_TAG"
                fi
            '''
        }
    }
}

// Asks the RunPod builder for an Android build or an iOS export and waits for it.
void runpodBuild(Map args, Map creds, String platform, List extraEnv) {
    unstash 'unity-ci-project'
    scripts(args)
    String tmp = pwd(tmp: true)
    List environment = ["PLATFORM=${platform}", "PROJECT_CONFIG=.github/unity-ci.json",
                        "RUNPOD_JOB_FILE=${tmp}/runpod-job-id"] + extraEnv
    if (params.DRY_RUN) {
        python(tmp)
        withEnv(environment + ["PATH+VENV=${tmp}/venv/bin"]) {
            sh 'python .unity-ci/scripts/request_build.py --dry-run'
        }
        return
    }
    withEnv(environment) {
        withCredentials([usernamePassword(credentialsId: creds.github, usernameVariable: 'GITHUB_USER', passwordVariable: 'GITHUB_TOKEN'),
                         string(credentialsId: creds.runpod, variable: 'RUNPOD_API_KEY')]) {
            // ios_archive.sh deletes the archive after a successful upload, so one left in the
            // release is from a failed Mac stage and can be reused: the tag pins the same code.
            if (platform == 'ios' && releaseHasAsset("Xcode-${env.RELEASE_TAG}.tar.gz")) {
                echo "Xcode-${env.RELEASE_TAG}.tar.gz is already in the release, skipping the export"
                return
            }
            python(tmp)
            withEnv(["PATH+VENV=${tmp}/venv/bin"]) {
                try {
                    sh 'python .unity-ci/scripts/request_build.py'
                } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException e) {
                    // Aborting or timing out kills the waiting script, but the RunPod job keeps building.
                    sh '''
                        if [ -f "$RUNPOD_JOB_FILE" ]; then
                            python .unity-ci/scripts/request_build.py --cancel "$(cat "$RUNPOD_JOB_FILE")"
                        fi
                    '''
                    throw e
                }
            }
        }
    }
}

void iosUpload(Map args, Map creds) {
    scripts(args)
    withEnv(["RUNNER_TEMP=${pwd(tmp: true)}"]) {
        withCredentials([
            usernamePassword(credentialsId: creds.github, usernameVariable: 'GITHUB_USER', passwordVariable: 'GITHUB_TOKEN'),
            string(credentialsId: creds.ascKeyId, variable: 'ASC_KEY_ID'),
            string(credentialsId: creds.ascIssuerId, variable: 'ASC_ISSUER_ID'),
            string(credentialsId: creds.ascKeyP8, variable: 'ASC_KEY_P8'),
            string(credentialsId: creds.iosDistP12, variable: 'IOS_DIST_P12'),
            string(credentialsId: creds.iosDistP12Password, variable: 'IOS_DIST_P12_PASSWORD'),
        ]) {
            sh 'bash .unity-ci/scripts/ios_archive.sh'
        }
    }
}

// The scripts at the version this library was loaded at, so @v1 runs the v1 scripts.
void scripts(Map args) {
    String ref = args.unityCiRef ?: env["library.${LIBRARY}.version"] ?: 'v1'
    withEnv(["UNITY_CI_REPO=${args.unityCiRepo ?: UNITY_CI_REPO}", "UNITY_CI_REF=${ref}"]) {
        sh '''
            rm -rf .unity-ci
            git init -q .unity-ci
            git -C .unity-ci fetch -q --depth 1 "$UNITY_CI_REPO" "$UNITY_CI_REF"
            git -C .unity-ci checkout -q FETCH_HEAD
            echo "unity-ci scripts: $UNITY_CI_REF ($(git -C .unity-ci rev-parse --short HEAD))"
        '''
    }
}

// A venv with the scripts' requirements in the build's temp folder; installs uv for the
// agent's user when the agent has none.
void python(String tmp) {
    withEnv(["VENV=${tmp}/venv"]) {
        sh '''
            export PATH="$HOME/.local/bin:$PATH"
            if ! command -v uv > /dev/null; then
                curl -LsSf https://astral.sh/uv/install.sh | env UV_NO_MODIFY_PATH=1 sh
            fi
            uv venv -q --allow-existing --python 3.12 "$VENV"
            uv pip install -q --python "$VENV" -r .unity-ci/scripts/requirements.txt
        '''
    }
}

// git over HTTPS with the GitHub token, without putting it in a URL or the git config.
void github(Map creds, Closure body) {
    withCredentials([usernamePassword(credentialsId: creds.github, usernameVariable: 'GITHUB_USER', passwordVariable: 'GITHUB_TOKEN')]) {
        withEnv(['GIT_CONFIG_COUNT=1', 'GIT_CONFIG_KEY_0=credential.helper',
                 'GIT_CONFIG_VALUE_0=!f() { echo username=x-access-token; echo "password=$GITHUB_TOKEN"; }; f']) {
            body()
        }
    }
}

boolean releaseHasAsset(String name) {
    int status = 1
    withEnv(["ASSET=${name}"]) {
        status = sh(returnStatus: true, script: '''
            curl -fsSL -H "Authorization: Bearer $GITHUB_TOKEN" \
                "https://api.github.com/repos/$GITHUB_REPOSITORY/releases/tags/$RELEASE_TAG" 2>/dev/null |
            python3 -c 'import json, os, sys; sys.exit(0 if any(a["name"] == os.environ["ASSET"] for a in json.load(sys.stdin)["assets"]) else 1)'
        ''')
    }
    return status == 0
}

@NonCPS
static String githubRepo(String url) {
    def match = url =~ /github\.com[:\/]([^\/]+\/[^\/]+?)(\.git)?\/?$/
    if (!match) {
        throw new IllegalArgumentException("${url} is not a github.com repo; pass githubRepo: 'owner/name'")
    }
    return match[0][1]
}

@NonCPS
static Map keyValues(String text) {
    text.readLines().findAll { it.contains('=') }.collectEntries { line ->
        int at = line.indexOf('=')
        [(line.substring(0, at)): line.substring(at + 1)]
    }
}
