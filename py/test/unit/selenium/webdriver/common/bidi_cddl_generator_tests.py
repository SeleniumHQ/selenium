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

"""Unit tests for group-reference expansion in the CDDL generator (``py/generate_bidi.py``).

``bidi_generator_tests.py`` covers ``generate_bidi_protocol``; nothing exercised this path of
``CddlParser._extract_type_fields`` without a browser, so a regression would only show up as a
missing field on an event payload such as ``browsingContext.contextCreated``.
"""

import pytest
from generate_bidi import CddlParser


@pytest.fixture
def parser(tmp_path):
    cddl = tmp_path / "empty.cddl"
    cddl.write_text("", encoding="utf-8")
    parser = CddlParser(str(cddl))
    parser.definitions = {
        "x.BaseInfo": "{\n  url: text,\n  ?title: text,\n}",
        "x.Loop": "{\n  x.Loop,\n  name: text,\n}",
    }
    return parser


def test_a_group_reference_is_expanded_after_the_types_own_fields(parser):
    fields = parser._extract_type_fields("{\n  context: text,\n  x.BaseInfo,\n}")

    assert list(fields) == ["context", "url", "title"]


def test_an_own_field_wins_over_a_referenced_field_of_the_same_name(parser):
    fields = parser._extract_type_fields("{\n  x.BaseInfo,\n  url: js-uint,\n}")

    assert fields == {"url": "js-uint", "title": "text"}


def test_a_choice_alternative_is_not_treated_as_a_group_reference(parser):
    assert parser._extract_type_fields("(\n  x.Other /\n  x.BaseInfo\n)") == {}


def test_a_bare_type_alias_is_not_expanded(parser):
    assert parser._extract_type_fields("x.BaseInfo") == {}


def test_a_self_referencing_group_does_not_recurse_forever(parser):
    assert parser._extract_type_fields("{\n  x.Loop,\n}") == {"name": "text"}


def test_a_reference_to_an_unknown_group_is_ignored(parser):
    assert parser._extract_type_fields("{\n  x.Unknown,\n  id: text,\n}") == {"id": "text"}
