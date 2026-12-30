//! One interactive Rune tree per tab, with one printer state and a shared font atlas.
use crate::{app::State, view};
use rune::{
    Runtime,
    runtime::{RuntimeCore, RuntimeHooks},
};
use std::{mem::swap, time::Instant};

pub(crate) struct Tree {
    pub core: RuntimeCore,
    hooks: RuntimeHooks<State>,
    hidden_at: Instant,
}

impl Tree {
    pub fn new() -> Box<Self> {
        let placeholder = rune::text::TextSystem::with_config(
            rune::text::FontConfig::new()
                .bundled_fonts(false)
                .system_fonts(false),
        );
        let mut core =
            RuntimeCore::new_scratch((1280., 800.), rune::Env::new(true, 1.), placeholder);
        let backing = core.images.backing();
        core.set_renderer_kind(rune::RendererKind::Gpu);
        core.images.set_backing(backing);
        core.set_spatial_nodes_enabled(false);
        core.track_marks = true;
        Box::new(Self {
            core,
            hooks: RuntimeHooks::new(view::view),
            hidden_at: Instant::now(),
        })
    }

    // Share glyphs across tabs. Keep image residency with each tree so
    // visiting a text-only tab cannot evict the Files preview.
    fn exchange(&mut self, rt: &mut Runtime<State>) {
        swap(&mut self.core.text, &mut rt.text);
        let mut poll = rt.poll;
        let mut key = rt.on_key;
        rt.swap_parts(&mut self.core, &mut poll, &mut key, &mut self.hooks);
    }

    pub fn warm(rt: &mut Runtime<State>, page: usize) -> Box<Self> {
        let mut tree = Self::new();
        tree.exchange(rt);
        let poll = rt.poll.take();
        let old_page = std::mem::replace(&mut rt.state.page, page);
        let tool = std::mem::replace(&mut rt.state.tool, rt.state.status.tool);
        rt.frame_after_gap(0.);
        rt.state.page = old_page;
        rt.state.tool = tool;
        rt.poll = poll;
        tree.exchange(rt);
        tree
    }

    pub fn activate(&mut self, rt: &mut Runtime<State>, page: usize) -> bool {
        let focused = rt.window_focused();
        rt.window_focus(false);
        rt.state.enter_page(page);
        self.exchange(rt);
        rt.window_focus(focused);
        // Reconcile changes made while hidden before accepting another touch.
        rt.update(|_, tx| tx.instant());
        // Advance the outgoing press animation through time spent hidden.
        // Settle without moving a scrolled file list to its end.
        rt.core_mut().settle_reveal();
        let gap = self.hidden_at.elapsed();
        self.hidden_at = Instant::now();
        rt.frame_after_gap(gap.as_secs_f64())
    }
}

#[cfg(all(test, not(feature = "machine")))]
#[test]
fn parking_cancels_holds_and_rechecks_controls_before_input() {
    use rune::TouchPhase;
    let mut rt = Runtime::new(
        State::new(),
        view::view,
        (1280., 800.),
        rune::Env::new(true, 1.),
    );
    rt.window_focus(true);
    rt.frame(0.);
    let mut other = Tree::warm(&mut rt, 2);
    other.activate(&mut rt, 2);
    rt.touch(1, TouchPhase::Started, 200., 610., 0.1);
    rt.frame(0.016);
    assert!(rt.state.hold.is_some());
    other.activate(&mut rt, 0);
    assert!(rt.state.hold.is_none());
    rt.touch(1, TouchPhase::Ended, 200., 610., 0.2);
    rt.frame(0.016);
    rt.state.status.read_only = true;
    other.activate(&mut rt, 2);
    rt.touch(2, TouchPhase::Started, 200., 610., 1.3);
    rt.frame(0.016);
    assert!(rt.state.hold.is_none());
    assert!(rt.state.status.xyz.is_none());
}
