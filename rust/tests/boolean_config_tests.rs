// Licensed to the Software Freedom Conservancy (SFC) under one
// or more contributor license agreements.  See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership.  The SFC licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License.  You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.

use std::process::{Command, Output};

const INSECURE_WARNING: &str = "TLS certificate validation is disabled";

fn temp_cache() -> tempfile::TempDir {
    tempfile::tempdir().expect("Unable to create temporary cache folder")
}

fn run(cache: &tempfile::TempDir, env: Option<(&str, &str)>) -> Output {
    let mut command = Command::new(env!("CARGO_BIN_EXE_selenium-manager"));
    command.args([
        "--cache-path",
        &cache.path().to_string_lossy(),
        "--browser",
        "chrome",
        "--offline",
    ]);
    if let Some((key, value)) = env {
        command.env(key, value);
    }
    command.output().expect("Unable to run selenium-manager")
}

fn stdout(output: &Output) -> String {
    String::from_utf8_lossy(&output.stdout).to_string()
}

fn stderr(output: &Output) -> String {
    String::from_utf8_lossy(&output.stderr).to_string()
}

#[test]
fn insecure_env_accepts_common_truthy_values() {
    for value in ["1", "True", "TRUE", "yes", "ON"] {
        let cache = temp_cache();
        let output = run(&cache, Some(("SE_INSECURE", value)));

        assert!(
            stdout(&output).contains(INSECURE_WARNING),
            "SE_INSECURE={value} was ignored: {}",
            stderr(&output)
        );
    }
}

#[test]
fn insecure_env_accepts_common_falsy_values() {
    for value in ["0", "False", "no", "OFF"] {
        let cache = temp_cache();
        let output = run(&cache, Some(("SE_INSECURE", value)));

        assert!(
            !stdout(&output).contains(INSECURE_WARNING),
            "SE_INSECURE={value} was treated as true"
        );
    }
}

#[test]
fn insecure_config_accepts_string_boolean() {
    let cache = temp_cache();
    std::fs::write(cache.path().join("se-config.toml"), "insecure = \"true\"\n")
        .expect("Unable to write config file");
    let output = run(&cache, None);

    assert!(
        stdout(&output).contains(INSECURE_WARNING),
        "se-config.toml string boolean was not honoured: {}",
        stderr(&output)
    );
}

#[test]
fn unrecognized_env_value_is_reported() {
    let cache = temp_cache();
    let output = run(&cache, Some(("SE_INSECURE", "sometimes")));

    assert!(
        stderr(&output).contains("SE_INSECURE"),
        "unrecognized value was dropped without a message"
    );
}
