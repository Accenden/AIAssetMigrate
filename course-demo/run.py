"""Run one AIAssetMigrate Case with the signed-in host model and the course runner."""

import argparse
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time

HERE = Path(__file__).resolve().parent
JAR = HERE / "my-agent.jar"
RESULTS = HERE / "results"
IMAGE = "aiassetmigrate:kuma"


def run_docker(mode, bridge):
    command = [
        "docker", "run", "--rm",
        "--mount", f"type=bind,source={bridge},target=/model",
        "--mount", f"type=bind,source={RESULTS},target=/results",
    ]
    if mode == "evaluate":
        command.extend(["-e", "KUMA_API_KEY", "-e", "KUMA_MAX_STEPS", IMAGE])
    else:
        command.extend(["-e", "PREFLIGHT_INPUTS", "-e", "PREFLIGHT_EXPECTED",
                        IMAGE, "python", "preflight.py"])
    return subprocess.call(command)


def run_local(bridge):
    # Development only. Keep the SDK's evidence directory outside the temporary workspace.
    import preflight

    with tempfile.TemporaryDirectory(prefix="aam-workspace-") as directory:
        workspace = Path(directory)
        shutil.copyfile(JAR, workspace / JAR.name)
        shutil.copytree(HERE.parent / "test-env" / "samples" / "clean", workspace / "assets")
        (workspace / "output").mkdir()
        os.environ["AAM_MODEL_DIR"] = str(bridge)
        preflight.main(workspace=workspace, results=RESULTS, local=True)
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=["local", "preflight", "evaluate"])
    mode = parser.parse_args().mode
    if not JAR.is_file():
        parser.error("Copy the built AIAssetMigrate JAR to course-demo/my-agent.jar first.")
    if mode == "evaluate" and not os.environ.get("KUMA_API_KEY"):
        parser.error("Set KUMA_API_KEY in this terminal before running an official Case.")
    if mode != "local" and not shutil.which("docker"):
        parser.error("Start Docker Desktop and open a terminal with docker on PATH.")
    RESULTS.mkdir(exist_ok=True)
    env = {k: v for k, v in os.environ.items() if not k.startswith(("KUMA_", "DEFUZEX_", "OTEL_"))}
    with tempfile.TemporaryDirectory(prefix="aam-model-") as directory:
        bridge = Path(directory)
        host = subprocess.Popen(
            ["java", "-cp", str(JAR), "io.github.aiassetmigrate.cli.ModelBridge", directory],
            env=env, stdin=subprocess.DEVNULL,
        )
        try:
            deadline = time.monotonic() + 30
            while not (bridge / "ready").exists():
                if host.poll() is not None or time.monotonic() > deadline:
                    sys.exit("Windows model connection failed. Verify auth status and Java 21.")
                time.sleep(0.1)
            if mode == "local":
                return run_local(bridge)
            return run_docker(mode, bridge)
        finally:
            (bridge / "stop").touch()
            try:
                host.wait(timeout=5)
            except subprocess.TimeoutExpired:
                host.kill()
                host.wait()


if __name__ == "__main__":
    sys.exit(main())
