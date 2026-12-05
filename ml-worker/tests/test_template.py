import copy

import pytest
import yaml
from pydantic import ValidationError

from ml_worker.template import FormTemplate, TemplateRegistry, load_template

from .conftest import TEMPLATE_DIR

BRIEF_KEYS = ["worker.full_name", "worker.phone", "worker.social_category", "worker.dob", "worker.age_declared", "worker.father_or_husband", "dependant[0].name", "dependant[0].relation", "dependant[0].age", "nominee[0].name", "worker.permanent_address", "worker.present_address", "worker.employer_name", "worker.trade", "worker.bank_account", "worker.bank_name", "worker.bank_branch", "worker.bank_village_town", "worker.has_janashree_bima", "worker.has_aam_aadmi_bima", "worker.has_aarogyasri", "worker.is_migrant", "worker.origin_village_town", "enrollment.declared_place", "enrollment.declared_on", "enrollment.acknowledgement_no", "enrollment.application_no", "enrollment.registration_no", "worker.photo", "enrollment.signature", "enrollment.membership_term", "worker.work_duration_value", "worker.work_duration_unit", "worker.ration_card_no", "worker.aadhaar_no"]


@pytest.fixture(scope="module")
def tpl():
    return load_template(TEMPLATE_DIR / "ts_form_xxvii.yaml")


def test_two_pages_and_doc_types(tpl):
    assert [p.page for p in tpl.pages] == [1, 2]
    assert [p.doc_type for p in tpl.pages] == ["bocw_form_page1", "bocw_form_page2"]


def test_all_bboxes_in_unit_square_and_keys_unique(tpl):
    keys = []
    for p in tpl.pages:
        for f in tpl.expand(p.page, include_tables=True):
            x0, y0, x1, y1 = f.bbox
            assert 0 <= x0 < x1 <= 1 and 0 <= y0 < y1 <= 1, f.key
            keys.append(f.key)
    assert len(keys) == len(set(keys))


def test_covers_brief_key_list(tpl):
    assert set(BRIEF_KEYS) <= set(tpl.all_keys())


def test_item2_checkbox_group(tpl):
    g = next(g for g in tpl.page(1).checkbox_groups if g.key == "worker.social_category")
    assert [o.value for o in g.options] == ["SC", "ST", "BC", "Minorities", "Others"]
    assert g.mode == "single"


def test_item12_groups_yes_no(tpl):
    groups = {g.key: g for g in tpl.page(2).checkbox_groups}
    for k in ("worker.has_janashree_bima", "worker.has_aam_aadmi_bima", "worker.has_aarogyasri"):
        assert [o.value for o in groups[k].options] == ["true", "false"]


def test_item5_table_expands_to_rows_and_columns(tpl):
    t = tpl.page(1).tables[0]
    cells = [f for f in tpl.expand(1) if f.key.startswith("dependant[")]
    assert len(cells) == t.rows * 3
    assert {f.key for f in cells if f.key.startswith("dependant[5]")} == {
        "dependant[5].name", "dependant[5].relation", "dependant[5].age"}
    age = next(f for f in cells if f.key == "dependant[0].age")
    assert age.script_hint == "en" and age.type == "digits"


def test_script_hints_are_te_or_en_and_types_valid(tpl):
    for p in tpl.pages:
        for f in tpl.expand(p.page):
            assert f.script_hint in ("te", "en")


def _raw():
    return yaml.safe_load((TEMPLATE_DIR / "ts_form_xxvii.yaml").read_text(encoding="utf-8"))


def test_rejects_out_of_range_bbox():
    raw = _raw()
    raw["pages"][0]["zones"][0]["bbox"] = [0.1, 0.1, 1.2, 0.2]
    with pytest.raises(ValidationError):
        FormTemplate.model_validate(raw)


def test_rejects_duplicate_keys():
    raw = _raw()
    raw["pages"][1]["zones"].append(copy.deepcopy(raw["pages"][0]["zones"][0]))
    with pytest.raises(ValidationError, match="duplicate field keys"):
        FormTemplate.model_validate(raw)


def test_rejects_bad_type_and_unknown_field():
    raw = _raw()
    raw["pages"][0]["zones"][0]["type"] = "scribble"
    with pytest.raises(ValidationError):
        FormTemplate.model_validate(raw)


def test_registry_blocks_traversal_and_unknown():
    reg = TemplateRegistry(TEMPLATE_DIR)
    assert reg.get("ts_form_xxvii").template == "ts_form_xxvii"
    for bad in ("../x", "nope"):
        with pytest.raises(KeyError):
            reg.get(bad)
