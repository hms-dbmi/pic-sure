# Real-runtime checks (`SbxRuntimeChecks`)

The unit tests use a fake container runtime. `SbxRuntimeChecks` (in `src/test/java`, package `ai.workbench`) runs the real `ScratchStorage` and
`SandboxRunner` against a real Docker or Podman and the real sandbox image, and prints PASS or FAIL per check. It needs no Spring app, no model
and no credentials.

It is a manual tool: it is not a JUnit test, Surefire does not run it, and no CI job runs it. Run it after changing `ScratchStorage`,
`RuntimeCommands`, the runner or the sandbox image, and before relying on a new host.

**Do not run it next to an ai-service that is creating sessions on the same runtime.** The checks remove the `sbx-run-*` containers and
`sbx-scratch-*` volumes that appear while they run.

## Running it

The scripts in this folder can be run from anywhere. Run them as an ordinary user, not root.

### On a host with internet (the AIO, a throwaway EC2, the RHEL golden image)

From a checkout of the branch:

```sh
scripts/real-runtime/bootstrap-ec2.sh docker
scripts/real-runtime/bootstrap-ec2.sh podman
```

It installs JDK 25 and Maven under `~/.local/sbx-tools` if they are missing, builds the sandbox image with that host's own runtime, then
compiles and runs the checks. The log goes to `~/sbx-checks-logs`. `SKIP_IMAGE_BUILD=1` reuses a `pic-sure-sandbox:local` image already in the
runtime, to rerun the checks without a rebuild. Run as a normal user so that rootless Podman is what is tested. On Docker, the user must be
allowed to talk to the Docker daemon (usually the `docker` group).

`bootstrap-ec2.sh` builds the image for the host's own architecture. If you build it yourself (`sandbox-image/scripts/build-image.sh`), the
default is `linux/amd64`, which is right for the BDC tarball but wrong on an arm64 host such as an Apple-silicon Mac: run it as
`SBX_PLATFORM=linux/arm64 sandbox-image/scripts/build-image.sh docker`. Emulated, the sandbox starts and says `ready` but its kernel fails, and
the runner refuses it with a message naming `SBX_PLATFORM`.

### On a host with no internet

On a machine with JDK 25 and Maven, `package-checks.sh` builds `target/sbx-checks.tar.gz`: the compiled checks plus the six libraries they
need. Copy it, and the sandbox image tarball, to the host and unpack it. The host needs only a Java 25 runtime and the container runtime.

```sh
./sbx-checks/run-checks.sh docker --tarball sbx-image.tar
./sbx-checks/run-checks.sh podman --tarball sbx-image.tar
```

`--tarball` loads the image first, and `--image <tag or id>` tests a specific one (the pinned ID, to check that exact image). `--uid` and
`--log-dir` are also accepted; `run-checks.sh --help` lists them. `run-checks.sh` can also be run from the repository, where it builds the
bundle first.

The script prints the runtime, whether it is rootless, the storage root and the cgroup version (useful for `spike-bdc-readiness`), runs every
check, writes a log, and ends with a table of which `sbx-runner` acceptance criteria each check bears on and which it does not cover.

### If the checks fail with "the sandbox's output ended"

The runtime refused to start the container, and the service hides its stderr. Run `diagnose-start.sh podman` (or `docker`): it starts the
sandbox with the spec's flags, then without each flag group in turn, and shows which one the runtime refuses. On RHEL with rootless Podman the
usual one is `--cpus`: `enable-rootless-limits.sh` delegates the `cpu` controller to user sessions (needs sudo; log out and in afterwards).

## What it checks

- **Scratch lifecycle**: create a volume, write a file, read it back through a second container, overwrite it, clear all but a kept name,
  delete (twice, since a second delete must be a no-op), and confirm no volume or helper container is left.
- **Hardening as run**: a live scratch helper has no network and a read-only root (from `inspect`), and no capabilities and
  `no-new-privileges` (read from the helper's `/proc/1/status`, because `inspect` reports them differently on Docker and Podman); a helper
  never pulls an image.
- **Ownership**: the sandbox user can read a file the helper wrote and write its own, and the helper can clear what the sandbox user made,
  including a `0700` folder, a read-only file, a read-only tree and an unreadable nested folder. The helper runs as the sandbox uid.
- **Runner checks** (they start real sandboxes): a cell end to end reading the cohort file by name from `/scratch`; the sandbox as run
  (no network, read-only root, memory, swap, pids and CPU limits, no capabilities, `no-new-privileges`, seccomp, the sandbox uid, only the
  session volume mounted, a 64 MiB `/tmp`); conversations that share data and not variables, the kernel cap and `resetKernel`; a cell
  that ignores the interrupt, ended by the kernel shutdown with the data kept; a stopped bridge, ended by the container kill; a sandbox
  that cannot start; `restart` keeping the folder and its files; `replay` (a restarted kernel and a cleared folder, the cohort file kept,
  the same output hashes as the first run, and a cell that needed a cleared file failing); a paper read before
  and beside a loaded cohort, with the folder unchanged; and the sweep.

Not covered on a real runtime by these checks (fake tests only): idle expiry (it needs a 30 minute wait), a service crash and restart (`kill -9`
the ai-service, restart it, look for `sbx-*` leftovers), a wrong image ID, and a second `loadData` into a running sandbox, including one that
fails.

## Reading the result

Exit codes: `0` every check passed, `1` a check failed or could not clean up after itself, `2` no runtime or no image (nothing was run, and
nothing is reported as passed).

Each check makes its own volumes (`sbx-scratch-chk-<random>`) and removes them and any container using them when it ends, including on
Ctrl-C. It does not touch other `sbx-*` volumes. If a run reports something it could not remove, delete it by hand with
`docker volume rm --force <name>`.

The "never pulls an image" part tries `hello-world:latest`, which only proves something when the host has network access. It skips itself if
that image is already local.

To add a check, add an entry to `CHECKS` in `SbxRuntimeChecks`.

## Running it without the scripts

This is what the scripts do. Run it from the repository root.

1. Have the sandbox image loaded. Either build it (`sandbox-image/scripts/build-image.sh`, which tags `pic-sure-sandbox:local`), or load the
   tarball: `docker load -i sbx-image.tar`. Check with `docker image inspect pic-sure-sandbox:local`.
2. Compile the classes:

    ```sh
    mvn -pl services/pic-sure-ai-service -am test-compile
    ```

3. Run it:

    ```sh
    java -cp services/pic-sure-ai-service/target/classes:services/pic-sure-ai-service/target/test-classes \
      edu.harvard.hms.dbmi.avillach.ai.workbench.SbxRuntimeChecks
    ```

Settings are system properties, passed before `-cp` (for example `java -Dsbx.image=sha256:abc... -cp ...`):

| Property | Default | Use |
| -------- | ------- | --- |
| `-Dsbx.runtime` | `docker` | The CLI to call, for example `podman`. |
| `-Dsbx.image` | `pic-sure-sandbox:local` | Image tag or ID to run the helpers and sandbox from. Pass the pinned ID to check that exact image. |
| `-Dsbx.uid` | `10001` | The sandbox user's uid in the image (the `useradd` line in `sandbox-image/Dockerfile`). |
