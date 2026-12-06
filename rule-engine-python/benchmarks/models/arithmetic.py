"""Fixed synthetic workload for measuring transport overhead separately from computation."""


def evaluate(payload):
    values = payload["values"]
    total = sum(values)
    return {"sum": total, "maximum": max(values), "minimum": min(values), "count": len(values),
            "features": {"first": values[0], "last": values[-1]},
            "metadata": {"label": payload["label"], "identity": payload["identity"]}}
