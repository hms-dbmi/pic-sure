# Sandbox image: Python kernels and the bridge, nothing else.
# Built once elsewhere, `docker save`d, loaded on the no-internet host with
# `docker load` and pinned by image ID (see README.md).

# The digest is repeated on both FROM lines on purpose: the repo's base-images-pinned
# convention check and Dependabot both read it from the FROM line itself.
FROM python:3.12-slim-bookworm@sha256:44cf1793efa7c7a476bb0f2cff81443f4a072c90c1cb127e2924933daa3e8c64 AS build
RUN python -m venv /opt/venv
COPY requirements.txt /tmp/requirements.txt
# Wheels only (no compiler in the image), every file checked against its hash.
# The one exception is autograd-gamma (a lifelines dependency), which has no wheel on
# PyPI; it is pure Python, so building it from its hashed sdist needs no compiler.
RUN /opt/venv/bin/pip install --no-cache-dir --require-hashes \
      --only-binary=:all: --no-binary=autograd-gamma \
    -r /tmp/requirements.txt \
    && /opt/venv/bin/python -m pip uninstall -y pip \
    # Compile the bytecode here, hash-based so it does not depend on file times: the final root
    # is read-only, so a run-time import could not cache it and every kernel start would
    # recompile pandas, scipy and the rest. Only an optimisation, so a file that will not
    # compile must not fail the build.
    && (/opt/venv/bin/python -m compileall -q -j0 --invalidation-mode unchecked-hash /opt/venv || true) \
    && test -d /opt/venv/lib/python3.12/site-packages/pandas/__pycache__

FROM python:3.12-slim-bookworm@sha256:44cf1793efa7c7a476bb0f2cff81443f4a072c90c1cb127e2924933daa3e8c64
# No installs at run time: remove the package managers and the base's pip.
RUN rm -rf /usr/local/bin/pip* /usr/local/bin/wheel /usr/local/lib/python3.12/ensurepip \
    /usr/local/lib/python3.12/site-packages/pip* \
    /usr/local/lib/python3.12/site-packages/setuptools* \
    /usr/local/lib/python3.12/site-packages/wheel* \
    && rm -f /usr/bin/apt /usr/bin/apt-* /usr/bin/dpkg /usr/bin/dpkg-* \
    && useradd --uid 10001 --no-create-home --shell /usr/sbin/nologin sandbox \
    && mkdir /scratch && chown sandbox:sandbox /scratch

COPY --from=build /opt/venv /opt/venv
COPY bridge/ /opt/sandbox/
# COPY keeps the build checkout's modes, and a hardened build host (umask 027) leaves the files unreadable to the sandbox user.
RUN chmod -R u=rwX,go=rX /opt/sandbox

# The root is read-only at run time; /tmp (small tmpfs) and /scratch (the
# session volume) are the only writable places.
ENV HOME=/tmp \
    MPLCONFIGDIR=/tmp/mpl \
    IPYTHONDIR=/tmp/ipython \
    JUPYTER_RUNTIME_DIR=/tmp/jupyter \
    JUPYTER_PLATFORM_DIRS=1 \
    SBX_RUNTIME_DIR=/tmp/kernels \
    SBX_CWD=/scratch \
    PYTHONDONTWRITEBYTECODE=1 \
    PATH=/opt/venv/bin:/usr/local/bin:/usr/bin:/bin

USER sandbox
WORKDIR /opt/sandbox
ENTRYPOINT ["/opt/venv/bin/python", "-I", "/opt/sandbox/bridge.py"]
