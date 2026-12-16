# Licensed to the Software Freedom Conservancy (SFC) under one
# or more contributor license agreements.  See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership.  The SFC licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License.  You may obtain a copy of the License at
#
#   http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing,
# software distributed under the License is distributed on an
# "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
# KIND, either express or implied.  See the License for the
# specific language governing permissions and limitations
# under the License.


"""Check the Python BiDi modules that Bazel includes in the wheel."""

import os
import subprocess
import sys
from pathlib import Path

from mypy import api
from python.runfiles import Runfiles


def locate(runfiles: Runfiles, name: str) -> str:
    path = runfiles.Rlocation(name)
    if path is None:
        raise FileNotFoundError(name)
    return path


def main() -> int:
    runfiles = Runfiles.Create()
    ruff, config, *modules = (locate(runfiles, name) for name in sys.argv[1:])
    # Keep Python imports and lint configuration relative to the built package.
    os.chdir(Path(config).parent)
    # Bazel marks generated files as executable; they are modules, not scripts, so they need no shebang.
    check = subprocess.run(
        [ruff, "check", "--no-cache", "--no-fix", "--ignore", "EXE002", "--config", config, *modules], check=False
    )
    format_check = subprocess.run([ruff, "format", "--no-cache", "--check", "--config", config, *modules], check=False)
    for name, result in (("ruff check", check), ("ruff format --check", format_check)):
        if result.returncode < 0:
            print(f"{name} was terminated by signal {-result.returncode}", file=sys.stderr)
    stdout, stderr, type_status = api.run(["--config-file", config, "--cache-dir", os.devnull, *modules])
    if stdout:
        print(stdout, end="")
    if stderr:
        print(stderr, end="", file=sys.stderr)
    return int(any((check.returncode, format_check.returncode, type_status)))


if __name__ == "__main__":
    sys.exit(main())
