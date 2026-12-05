"""Form template loader + schema validation (pydantic)."""
from __future__ import annotations

from collections import Counter
from pathlib import Path
from typing import Literal

import yaml
from pydantic import BaseModel, ConfigDict, Field, model_validator

FieldType = Literal["text", "digits", "date", "checkbox", "choice", "table", "image"]
Hint = Literal["te", "en"]
BBoxT = tuple[float, float, float, float]


def _check_bbox(b: tuple[float, ...], what: str) -> None:
    if len(b) != 4 or any(not 0.0 <= v <= 1.0 for v in b):
        raise ValueError(f"{what}: bbox {b} must have 4 values within [0, 1]")
    if not (b[0] < b[2] and b[1] < b[3]):
        raise ValueError(f"{what}: bbox {b} must satisfy x0<x1 and y0<y1")


class _Model(BaseModel):
    model_config = ConfigDict(extra="forbid")


class ZoneSpec(_Model):
    key: str
    item: str
    label: str
    bbox: BBoxT
    type: FieldType
    script_hint: Hint
    choices: list[str] = Field(default_factory=list)

    @model_validator(mode="after")
    def _v(self) -> ZoneSpec:
        _check_bbox(self.bbox, self.key)
        return self


class OptionSpec(_Model):
    value: str
    label: str | None = None
    bbox: BBoxT

    @model_validator(mode="after")
    def _v(self) -> OptionSpec:
        _check_bbox(self.bbox, f"option {self.value}")
        return self


class CheckboxGroupSpec(_Model):
    key: str
    item: str
    label: str
    mode: Literal["single", "multi"]
    script_hint: Hint
    options: list[OptionSpec] = Field(min_length=2)

    @model_validator(mode="after")
    def _v(self) -> CheckboxGroupSpec:
        vals = [o.value for o in self.options]
        if len(set(vals)) != len(vals):
            raise ValueError(f"{self.key}: duplicate option values")
        return self

    @property
    def bbox(self) -> BBoxT:
        o = self.options
        return (
            min(x.bbox[0] for x in o),
            min(x.bbox[1] for x in o),
            max(x.bbox[2] for x in o),
            max(x.bbox[3] for x in o),
        )


class TableColumnSpec(_Model):
    field: str
    x: tuple[float, float]  # relative to the table bbox, 0..1
    type: FieldType
    script_hint: Hint

    @model_validator(mode="after")
    def _v(self) -> TableColumnSpec:
        if not (0.0 <= self.x[0] < self.x[1] <= 1.0):
            raise ValueError(f"column {self.field}: x {self.x} must satisfy 0<=x0<x1<=1")
        return self


class TableSpec(_Model):
    key: str
    item: str
    label: str
    bbox: BBoxT
    rows: int = Field(ge=1, le=50)
    columns: list[TableColumnSpec] = Field(min_length=1)

    @model_validator(mode="after")
    def _v(self) -> TableSpec:
        _check_bbox(self.bbox, self.key)
        return self


class PageSpec(_Model):
    page: int = Field(ge=1)
    doc_type: str
    description: str = ""
    zones: list[ZoneSpec] = Field(default_factory=list)
    checkbox_groups: list[CheckboxGroupSpec] = Field(default_factory=list)
    tables: list[TableSpec] = Field(default_factory=list)


class ExpandedField(_Model):
    """One OCR-able unit after expanding checkbox groups and table cells."""

    key: str
    type: FieldType
    bbox: BBoxT
    script_hint: Hint
    options: tuple[str, ...] = ()
    multi: bool = False
    item: str = ""
    label: str = ""


class FormTemplate(_Model):
    template: str
    version: int
    calibration: str
    pages: list[PageSpec] = Field(min_length=1)

    @model_validator(mode="after")
    def _unique(self) -> FormTemplate:
        pages = [p.page for p in self.pages]
        if len(set(pages)) != len(pages):
            raise ValueError("duplicate page numbers")
        keys = [f.key for p in self.pages for f in self.expand(p.page, include_tables=True)]
        dups = sorted(k for k, n in Counter(keys).items() if n > 1)
        if dups:
            raise ValueError(f"duplicate field keys: {dups}")
        return self

    def page(self, number: int) -> PageSpec:
        for p in self.pages:
            if p.page == number:
                return p
        raise KeyError(f"template {self.template} has no page {number}")

    def expand(self, page: int, include_tables: bool = False) -> list[ExpandedField]:
        """Flat list of fields for a page. Table cells use keys like dependant[0].name."""
        p = self.page(page)
        out: list[ExpandedField] = []
        for z in p.zones:
            out.append(
                ExpandedField(
                    key=z.key, type=z.type, bbox=z.bbox, script_hint=z.script_hint,
                    options=tuple(z.choices), item=z.item, label=z.label,
                )
            )
        for g in p.checkbox_groups:
            out.append(
                ExpandedField(
                    key=g.key, type="checkbox", bbox=g.bbox, script_hint=g.script_hint,
                    options=tuple(o.value for o in g.options), multi=g.mode == "multi",
                    item=g.item, label=g.label,
                )
            )
        for t in p.tables:
            x0, y0, x1, y1 = t.bbox
            if include_tables:
                out.append(ExpandedField(key=t.key, type="table", bbox=t.bbox, script_hint="te",
                                         item=t.item, label=t.label))
            row_h = (y1 - y0) / t.rows
            for r in range(t.rows):
                for c in t.columns:
                    w = x1 - x0
                    out.append(
                        ExpandedField(
                            key=f"{t.key}[{r}].{c.field}", type=c.type,
                            bbox=(x0 + c.x[0] * w, y0 + r * row_h, x0 + c.x[1] * w, y0 + (r + 1) * row_h),
                            script_hint=c.script_hint, item=t.item, label=f"{t.label} row {r + 1} {c.field}",
                        )
                    )
        return out

    def all_keys(self) -> list[str]:
        return [f.key for p in self.pages for f in self.expand(p.page, include_tables=True)]


def load_template(path: Path) -> FormTemplate:
    with open(path, encoding="utf-8") as fh:
        return FormTemplate.model_validate(yaml.safe_load(fh))


class TemplateRegistry:
    """Loads templates lazily from a directory: <dir>/<template_name>.yaml."""

    def __init__(self, directory: Path):
        self.directory = Path(directory)
        self._cache: dict[str, FormTemplate] = {}

    def get(self, name: str) -> FormTemplate:
        if not name.replace("_", "").isalnum():  # block path traversal via payload
            raise KeyError(f"invalid template name '{name}'")
        if name not in self._cache:
            path = self.directory / f"{name}.yaml"
            if not path.is_file():
                raise KeyError(f"unknown template '{name}'")
            self._cache[name] = load_template(path)
        return self._cache[name]
