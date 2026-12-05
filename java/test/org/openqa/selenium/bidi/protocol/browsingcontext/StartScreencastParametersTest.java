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

package org.openqa.selenium.bidi.protocol.browsingcontext;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTests")
class StartScreencastParametersTest {

  @Test
  void destinationFolderIsOmittedWhenNotSet() {
    Map<String, Object> map = new StartScreencastParameters("ctx-1").toMap();

    assertThat(map).containsEntry("context", "ctx-1");
    assertThat(map).doesNotContainKey("destinationFolder");
  }

  @Test
  void destinationFolderIsSentWhenSet() {
    Map<String, Object> map =
        new StartScreencastParameters("ctx-1").setDestinationFolder("/tmp/screencasts").toMap();

    assertThat(map).containsEntry("destinationFolder", "/tmp/screencasts");
  }

  @Test
  void clearingDestinationFolderOmitsIt() {
    Map<String, Object> map =
        new StartScreencastParameters("ctx-1")
            .setDestinationFolder("/tmp/screencasts")
            .setDestinationFolder(null)
            .toMap();

    assertThat(map).doesNotContainKey("destinationFolder");
  }
}
