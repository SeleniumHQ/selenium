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

"""Build the Sphinx site without writing generated files to the checkout."""

import argparse
import shutil
import tempfile
from pathlib import Path

from sphinx.cmd.build import main as sphinx_main

from generate_api_module_listing import generate_listing


def main() -> int:
    """Stage declared inputs, generate the API index, and run Sphinx."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, required=True)
    parser.add_argument("--html", type=Path, required=True)
    parser.add_argument("--doctrees", type=Path, required=True)
    parser.add_argument("--release")
    parser.add_argument("sources", nargs="*", type=Path)
    args = parser.parse_args()

    with tempfile.TemporaryDirectory() as staging_dir:
        source_dir = Path(staging_dir)
        for source in [args.config, *args.sources]:
            destination = source_dir / source.relative_to(args.config.parent)
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, destination)

        generate_listing(source_dir / "api.rst")
        sphinx_args = ["-b", "html", "-d", str(args.doctrees.resolve())]
        if args.release:
            version = ".".join(args.release.split(".")[:2])
            sphinx_args += ["-D", f"release={args.release}", "-D", f"version={version}"]
        return sphinx_main([*sphinx_args, str(source_dir), str(args.html.resolve())])


if __name__ == "__main__":
    raise SystemExit(main())
