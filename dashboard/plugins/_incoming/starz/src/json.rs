// Grow-line JSON shim (Phase 3): this guest's `StrList` grows on overflow
// (the azora-line semantics, kept distinct in guest-common as
// `GrowStrList` — see guest-common/src/json.rs). Every other name resolves
// to the common implementation unchanged, and `parse_string_array` delegates
// to the grow parser so local `crate::json::...` paths keep their exact
// pre-migration behaviour.

pub(crate) use guest_common::json::GrowStrList as StrList;
pub(crate) use guest_common::json::{decode_string, skip_value, skip_ws, Item, Writer};

pub(crate) fn parse_string_array(input: &'static [u8]) -> StrList {
    guest_common::json::parse_string_array_grow(input)
}
