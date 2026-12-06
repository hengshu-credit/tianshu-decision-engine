import pytest

from tianshu_runtime import wire
from tianshu_runtime.schema import Node


def test_output_structure_is_bounded_before_copying_a_shared_nested_graph():
    value = 0
    for _ in range(18):
        value = [value, value]
    with pytest.raises(wire.InputError, match="element limit"):
        Node().apply(value, "", True)


@pytest.mark.parametrize("raw", [b'{"field":"\\ud800"}', b'{"\\udfff":0}'])
def test_request_rejects_unpaired_unicode_surrogates_before_model_code(raw):
    with pytest.raises(wire.InputError, match="Unicode"):
        wire.decode(raw)
