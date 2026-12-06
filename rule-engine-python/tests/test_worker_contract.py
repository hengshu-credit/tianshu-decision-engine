import unittest

from test_worker_pool import WorkerFixture, key


class WorkerContractTest(WorkerFixture, unittest.IsolatedAsyncioTestCase):

    async def test_full_python_signature_and_strict_json(self):
        self.write("algorithm.py", """
            from __future__ import annotations
            from typing import NotRequired, TypedDict, Unpack
            class Options(TypedDict):
                currency: str
                enabled: NotRequired[bool]
            def predict(age: int, /, income: int, channel: str = "APP", *weights: float,
                        threshold: float = .5, **options: Unpack[Options]):
                return {"args": [age, income, channel, *weights], "threshold": threshold, **options}
        """)
        contract = await self.prepare(entrypoint={"kind": "FUNCTION", "target": "algorithm:predict",
                                                  "inputMode": "PARAMETERS"})
        self.assertEqual(contract["inputSchema"]["required"], ["age", "income", "options"])
        payload = {"age": 30, "income": 9007199254740993, "weights": [.8],
                   "threshold": 0, "options": {"currency": "CNY", "enabled": False}}
        self.assertEqual(await self.infer(payload), {"args": [30, 9007199254740993, "APP", .8],
                         "threshold": 0, "currency": "CNY", "enabled": False})
        for changes in [{"income": True}, {"age": None}, {"weights": ["0.8"]}, {"options": {}},
                        {"options": {"currency": "CNY", "age": 5}}, {"weights": None}]:
            await self.expect_failure("INVALID_INPUT", self.infer({**payload, **changes}))
        await self.expect_failure("INVALID_INPUT", self.infer(b'{"age":1,"age":1}'))
        await self.expect_failure("INVALID_INPUT", self.infer(b'{"age":NaN}'))

    async def test_recursive_aliases_default_copies_and_exact_output(self):
        self.write("algorithm.py", """
            from typing import Annotated, NotRequired, TypedDict
            from decimal import Decimal
            from tianshu import field, model
            class Line(TypedDict):
                amount: Annotated[Decimal, field(alias="total", aliases=["prior"])]
                discount: NotRequired[int | None]
            class Payload(TypedDict):
                lines: list[Line]
            @model(inputs={"scratch": field(list[int], default=[])},
                   outputs={"amount": field(Decimal, alias="due"), "seen": int, "optional": bool})
            def predict(data):
                data["scratch"].append(1)
                return {"amount": data["lines"][0]["amount"], "seen": len(data["scratch"]),
                        "optional": "discount" in data["lines"][0]}
            predict.__annotations__["data"] = TypedDict("Request", {"lines": list[Line],
                "scratch": NotRequired[list[int]]})
        """)
        contract = await self.prepare()
        self.assertEqual(contract["inputSchema"]["properties"]["lines"]["items"]["required"], ["total"])
        self.assertEqual(await self.infer({"lines": [{"total": "9007199254740993.56"}]}),
                         {"due": "9007199254740993.56", "seen": 1, "optional": False})
        self.assertEqual(await self.infer({"lines": [{"prior": "0.00", "discount": None}]}),
                         {"due": "0.00", "seen": 1, "optional": True})
        for item in [{"amount": "1"}, {"total": "1", "prior": "1"}, {"total": 1}, {"total": None}]:
            await self.expect_failure("INVALID_INPUT", self.infer({"lines": [item]}))

    async def test_resource_preload_lazy_dependency_lifecycle_and_schema_freeze(self):
        self.write("resources.py", """
            from tianshu import resource, shutdown, warmup
            def event(value):
                with open("events", "a") as out:
                    out.write(value)
            @resource
            def base():
                event("B")
                return 3
            @resource(preload=False)
            def extra():
                event("E")
                return base() + 7
            @warmup
            def warmed():
                event("W")
            @shutdown
            def closed():
                event("S")
        """)
        self.write("algorithm.py", """
            from tianshu import model
            from resources import extra
            @model(input_mode="parameters", output_name="score")
            def predict(a: int) -> int:
                return a + extra()
        """)
        cfg = {"entrypoint": {"kind": "FUNCTION", "target": "algorithm:predict", "inputMode": "PARAMETERS"}}
        meta = await self.prepare(**cfg)
        self.assertEqual((self.root / "events").read_text(), "BW")
        self.assertEqual(await self.infer({"a": 1}), {"score": 11})
        self.assertEqual(await self.infer({"a": 2}), {"score": 12})
        self.assertEqual((self.root / "events").read_text(), "BWE")
        await self.sup.drain(key())
        self.assertEqual((self.root / "events").read_text(), "BWES")
        await self.expect_failure("MODEL_ERROR", self.prepare(**cfg, contractDigest="0" * 64))
        self.assertEqual(len(meta["contractDigest"]), 64)

    async def test_output_values_are_validated_without_filling_defaults(self):
        self.write("algorithm.py", """
            from tianshu import field, model
            @model(outputs={"score": field(int, ge=0)})
            def predict(data):
                if "bad" in data:
                    return {"score": -1}
                return {}
        """)
        await self.prepare()
        await self.expect_failure("MODEL_ERROR", self.infer({}))

    async def test_explicit_schema_uses_only_bounded_local_references(self):
        self.write("algorithm.py", "def predict(data): return data")
        schema = {"type": "object", "properties": {"n": {"$ref": "#/$defs/positive"}},
                  "required": ["n"], "additionalProperties": False,
                  "$defs": {"positive": {"type": "integer", "minimum": 1}}}
        await self.prepare(inputSchema=schema, outputSchema=schema)
        self.assertEqual(await self.infer({"n": 7}), {"n": 7})
        await self.expect_failure("INVALID_INPUT", self.infer({"n": 0}))
        await self.expect_failure("INVALID_INPUT", self.infer({"n": 1, "extra": 2}))
        await self.sup.drain(key())
        await self.expect_failure("MODEL_ERROR", self.prepare(contract={"inputSchema": {"$ref": "https://example.invalid/schema"}}))

    async def test_frozen_contract_includes_nested_accepted_aliases(self):
        def write_model(alias):
            self.write("algorithm.py", f"""
                from typing import Annotated, TypedDict
                from tianshu import field
                class Item(TypedDict):
                    count: Annotated[int, field(alias="total", aliases=["{alias}"])]
                class Payload(TypedDict):
                    items: list[Item]
                def predict(data: Payload):
                    return {{"count": data["items"][0]["count"]}}
            """)
        write_model("previousCount")
        old = await self.prepare()
        self.assertEqual(await self.infer({"items": [{"previousCount": 4}]}), {"count": 4})
        await self.sup.drain(key())
        write_model("historyCount")
        await self.expect_failure("MODEL_ERROR", self.prepare(contractDigest=old["contractDigest"]))

    async def test_native_dataclass_enum_tuple_date_and_precise_decimal(self):
        self.write("types_model.py", """
            from dataclasses import dataclass
            from datetime import datetime
            from decimal import Decimal
            from enum import Enum
            class Tier(Enum):
                NORMAL = "A"
                REVIEW = "B"
            @dataclass
            class Loan:
                tier: Tier
                booked: datetime
                measures: tuple[int, Decimal]
        """)
        self.write("algorithm.py", """
            from __future__ import annotations
            from types_model import Loan
            def predict(data: Loan) -> Loan:
                assert data.booked.utcoffset() is not None and isinstance(data.measures, tuple)
                return data
        """)
        await self.prepare()
        sample = {"tier": "B", "booked": "2026-01-05T01:02:03+08:00", "measures": [0, "320.00"]}
        self.assertEqual(await self.infer(sample), sample)
        await self.expect_failure("INVALID_INPUT", self.infer({**sample, "booked": "2026-01-05T01:02:03"}))
        await self.expect_failure("INVALID_INPUT", self.infer({**sample, "tier": "X"}))
