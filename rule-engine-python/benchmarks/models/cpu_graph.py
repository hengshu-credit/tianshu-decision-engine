"""Synthetic CPU compatibility fixture: a real graph convolution and native scatter_max."""

import numpy as np
import pandas as pd
import torch
from pydantic import AliasChoices, BaseModel, ConfigDict, Field
from torch_geometric.nn import SimpleConv
from torch_scatter import scatter_max

from tianshu import model, resource


class Row(BaseModel):
    model_config = ConfigDict(extra="forbid")
    amount: int


class Input(BaseModel):
    model_config = ConfigDict(extra="forbid")
    nodes: list[float] = Field(validation_alias=AliasChoices("graphNodes", "oldGraphNodes"))
    rows: list[Row]


@resource
def graph():
    return SimpleConv(aggr="sum").eval()


@model(outputs={"propagated": list[float], "groupMax": list[float], "records": list[dict[str, int]],
                "vector": list[int], "largeId": int, "torchCpu": bool})
def predict(data: Input):
    with torch.inference_mode():
        x = torch.tensor(data.nodes, device="cpu").reshape(-1, 1)
        edges = torch.tensor([[0, 1, 2, 0], [1, 2, 1, 2]], dtype=torch.int64, device="cpu")
        propagated = graph()(x, edges).flatten()
        values, _ = scatter_max(propagated, torch.tensor([0, 1, 1]), dim_size=2)
    frame = pd.DataFrame([r.model_dump() for r in data.rows])
    return {"propagated": propagated, "groupMax": values, "records": frame,
            "vector": frame["amount"].to_numpy(dtype=np.int64),
            "largeId": np.int64(9007199254740993), "torchCpu": torch.version.cuda is None}
