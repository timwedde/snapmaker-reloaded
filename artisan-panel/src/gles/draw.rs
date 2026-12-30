//! GLES 3 painter for Artisan Panel. Each surface owns a dedicated
//! context, so bindings stay live and context teardown releases all GL objects.
use super::programs::Programs;
use glow::{Context, HasContext, PixelUnpackData};
use rune_paint::{Blend, Instance, Kind};
use rune_text::ATLAS_SIZE;
use std::time::{Duration, Instant};

pub(super) struct ImageTex {
    pub(super) tex: glow::Texture,
    width: u32,
    height: u32,
    content_gen: u64,
}

struct Target {
    previous: Vec<Instance>,
    image_damage: Vec<Bounds>,
    clear: Option<[f32; 4]>,
    fbo: glow::Framebuffer,
    tex: glow::Texture,
}

impl Target {
    unsafe fn new(gl: &Context) -> Result<Self, String> {
        unsafe {
            let tex = gl.create_texture()?;
            gl.active_texture(glow::TEXTURE1);
            gl.bind_texture(glow::TEXTURE_2D, Some(tex));
            for param in [glow::TEXTURE_MIN_FILTER, glow::TEXTURE_MAG_FILTER] {
                gl.tex_parameter_i32(glow::TEXTURE_2D, param, glow::NEAREST as i32);
            }
            gl.tex_storage_2d(glow::TEXTURE_2D, 1, glow::RGBA8, 1280, 800);
            let fbo = gl.create_framebuffer()?;
            gl.bind_framebuffer(glow::FRAMEBUFFER, Some(fbo));
            gl.framebuffer_texture_2d(
                glow::FRAMEBUFFER,
                glow::COLOR_ATTACHMENT0,
                glow::TEXTURE_2D,
                Some(tex),
                0,
            );
            if gl.check_framebuffer_status(glow::FRAMEBUFFER) != glow::FRAMEBUFFER_COMPLETE {
                return Err("Incomplete offscreen layer framebuffer".into());
            }

            gl.bind_texture(glow::TEXTURE_2D, None);
            gl.active_texture(glow::TEXTURE0);
            Ok(Self {
                tex,
                fbo,
                previous: Vec::new(),
                image_damage: Vec::new(),
                clear: None,
            })
        }
    }
}

#[derive(Clone, Copy)]
struct Sheet {
    mark: u32,
    dim: [f32; 4],
    closing: bool,
}

#[derive(Default)]
struct Transition {
    category: Option<usize>,
    sheet: Option<Sheet>,
    prior: Option<Target>,
    started: Option<Instant>,
}

struct Prepared {
    page: usize,
    clear: [f32; 4],
    items: Vec<Instance>,
}

impl Prepared {
    fn build(rt: &mut rune::Runtime<crate::app::State>, page: usize) -> Self {
        // Borrow the state and font cache only. The scratch tree has no input,
        // controller polling, focus, scroll state or animations from the live tree.
        let (live, mut app) = rt.split_mut();
        app.poll = None;
        let old_page = std::mem::replace(&mut app.state.page, page);
        let tool = std::mem::replace(&mut app.state.tool, app.state.status.tool);
        let placeholder = rune_text::TextSystem::with_config(
            rune_text::FontConfig::new()
                .bundled_fonts(false)
                .system_fonts(false),
        );
        let mut scratch = rune::runtime::RuntimeCore::new_scratch(
            (1280., 800.),
            rune::Env::new(true, 1.),
            placeholder,
        );
        scratch.set_renderer_kind(rune::RendererKind::Gpu);
        scratch.set_spatial_nodes_enabled(false);
        std::mem::swap(&mut scratch.text, &mut live.text);
        scratch.frame_after_gap(&mut app, 0.);
        std::mem::swap(&mut scratch.text, &mut live.text);
        app.state.page = old_page;
        app.state.tool = tool;

        Self {
            page,
            clear: scratch.clear_color(),
            items: std::mem::take(&mut scratch.instances),
        }
    }
}

pub(super) struct Painter {
    programs: Programs,
    pub(super) text: rune::render::cpu_boot::CpuPainter,
    frame: Target,
    // The active page lives in frame. Each parked page owns its damage history.
    pages: [Option<Target>; 5],
    page: usize,
    dark: Option<bool>,
    prepared: Option<Prepared>,
    transition: Transition,
    damage: Vec<Bounds>,
    batch: Vec<Instance>,
    order: Vec<(u32, usize)>,
    images: Vec<ImageTex>,
    layers: Vec<Target>,
    resets: u64,
}

impl Painter {
    pub(super) unsafe fn new(gl: &Context) -> Result<Self, String> {
        unsafe {
            let programs = Programs::new(gl)?;
            let frame = Target::new(gl)?;
            gl.bind_vertex_array(Some(gl.create_vertex_array()?));
            gl.bind_buffer(glow::ARRAY_BUFFER, Some(gl.create_buffer()?));
            for loc in 0..8 {
                gl.enable_vertex_attrib_array(loc);
                gl.vertex_attrib_divisor(loc, 1);
            }
            gl.pixel_store_i32(glow::UNPACK_ALIGNMENT, 1);
            gl.viewport(0, 0, 1280, 800);
            gl.enable(glow::BLEND);
            gl.blend_func(glow::ONE, glow::ONE_MINUS_SRC_ALPHA);
            Ok(Self {
                programs,
                text: rune::render::cpu_boot::CpuPainter::new(4),
                frame,
                pages: Default::default(),
                page: 0,
                dark: None,
                prepared: None,
                transition: Transition::default(),

                damage: Vec::new(),
                batch: Vec::new(),
                order: Vec::new(),
                images: Vec::new(),
                layers: Vec::new(),
                resets: 0,
            })
        }
    }

    unsafe fn take_page(&mut self, gl: &Context, page: usize) -> Result<Target, String> {
        match self.pages[page].take() {
            Some(target) => Ok(target),
            None => unsafe { Target::new(gl) },
        }
    }

    fn targets(&mut self) -> impl Iterator<Item = &mut Target> {
        std::iter::once(&mut self.frame)
            .chain(self.pages.iter_mut().flatten())
            .chain(&mut self.transition.prior)
    }

    fn invalidate(&mut self) {
        self.prepared = None;
        for target in self.targets() {
            target.clear = None;
            target.previous.clear();
            target.image_damage.clear();
        }
    }

    pub(super) fn cold_page(&self) -> Option<usize> {
        (1..self.pages.len()).find(|&i| {
            i != self.page && self.pages[i].as_ref().is_none_or(|t| t.previous.is_empty())
        })
    }

    // Leave an event-loop turn between layout and submission so queued
    // touches get priority. Only the live tree can present to the display.
    pub(super) unsafe fn warm_turn(
        &mut self,
        gl: &Context,
        rt: &mut rune::Runtime<crate::app::State>,
        page: usize,
    ) -> Result<Duration, String> {
        if let Some(scene) = self.prepared.take().filter(|s| s.page == page) {
            unsafe {
                let mut target = self.take_page(gl, page)?;
                std::mem::swap(&mut self.frame, &mut target);
                self.draw(gl, &scene.items, scene.clear)?;
                std::mem::swap(&mut self.frame, &mut target);
                self.pages[page] = Some(target);
                gl.flush();
            }
            return Ok(Duration::from_millis(350));
        }

        self.prepared = Some(Prepared::build(rt, page));
        self.text.fill_masks(&mut rt.text.atlas);
        // The next live frame uploads new masks and invalidates prepared
        // geometry if Rune recycled an atlas page in the meantime.
        Ok(Duration::from_millis(60))
    }

    // Reconcile the live scene before presenting even a fully warmed page.
    pub(super) unsafe fn present(
        &mut self,
        gl: &Context,
        rt: &mut rune::Runtime<crate::app::State>,
        force: bool,
    ) -> Result<bool, String> {
        unsafe {
            let page = rt.state.page;
            let switched = page != self.page;
            if self.dark != Some(rt.state.dark) {
                self.dark = Some(rt.state.dark);
                self.invalidate();
            }
            if switched {
                self.prepared = None;
                let next = self.take_page(gl, page)?;
                self.pages[self.page] = Some(std::mem::replace(&mut self.frame, next));
                self.page = page;
                self.transition.started = None;
                self.transition.sheet = None;
            }
            self.sync_atlases(gl, rt)?;
            // A marked scrim separates two independently retained scenes. Rune
            // still owns layout, clipping and input at the resting geometry.
            let boundary = rt
                .marks()
                .iter()
                .position(|&m| matches!(m, crate::view::MODAL_MARK | crate::view::KEYBOARD_MARK));
            let s = &rt.state;
            let category =
                (s.page == 4 && !s.setup && s.status.phase == crate::machine::Phase::Idle)
                    .then_some(s.settings_cat);
            let switch = boundary.is_none()
                && self.transition.sheet.is_none()
                && category.is_some()
                && self.transition.category.is_some()
                && category != self.transition.category;
            self.transition.category = category;
            let was_active = self.animating();
            let mut start = switch;
            if switch || boundary.is_some() {
                if self.transition.prior.is_none() {
                    self.transition.prior = Some(Target::new(gl)?);
                }
                if switch {
                    std::mem::swap(&mut self.frame, self.transition.prior.as_mut().unwrap());
                }
            }
            let items = &rt.instances;
            let mut changed = self.draw(
                gl,
                &items[..boundary.unwrap_or(items.len())],
                rt.clear_color(),
            )?;
            if let Some(i) = boundary {
                let mark = rt.marks()[i];
                start = self
                    .transition
                    .sheet
                    .is_none_or(|old| old.mark != mark || old.closing);
                self.transition.sheet = Some(Sheet {
                    mark,
                    dim: items[i].fill,
                    closing: false,
                });
                std::mem::swap(&mut self.frame, self.transition.prior.as_mut().unwrap());
                changed |= self.draw(gl, &items[i + 1..], [0.; 4])?;
                std::mem::swap(&mut self.frame, self.transition.prior.as_mut().unwrap());
            } else if let Some(sheet) = &mut self.transition.sheet {
                if !sheet.closing {
                    sheet.closing = true;
                    start = true;
                }
            } else if category.is_none() {
                self.transition.started = None;
            }
            // Faults and connection changes must be visible immediately.
            if s.status.error.is_some() || !s.status.connected {
                self.transition.started = None;
                if boundary.is_none() {
                    self.transition.sheet = None;
                }
            } else if start {
                self.transition.started = Some(Instant::now());
            }
            if !changed && !switched && !force && !was_active && !start {
                return Ok(false);
            }
            let elapsed = self
                .transition
                .started
                .map_or(1., |start| start.elapsed().as_secs_f32());
            let duration = if self.transition.sheet.is_some() {
                0.22
            } else {
                0.32
            };
            if elapsed >= duration {
                self.transition.started = None;
                if self.transition.sheet.is_some_and(|s| s.closing) {
                    self.transition.sheet = None;
                }
            }
            gl.bind_framebuffer(glow::DRAW_FRAMEBUFFER, None);
            gl.invalidate_framebuffer(glow::DRAW_FRAMEBUFFER, &[glow::COLOR]);
            if self.animating() || self.transition.sheet.is_some() {
                if let Some(sheet) = self.transition.sheet {
                    let t = crate::view::TE_EASE.eval((elapsed / duration).min(1.));
                    let visible = if sheet.closing { 1. - t } else { t };
                    let travel = if sheet.mark == crate::view::KEYBOARD_MARK {
                        480.
                    } else {
                        760.
                    };
                    gl.use_program(Some(self.programs.sheet));
                    gl.uniform_1_i32(
                        Some(&self.programs.offset),
                        ((1. - visible) * travel).round() as i32,
                    );
                    gl.uniform_4_f32_slice(
                        Some(&self.programs.dim),
                        &sheet.dim.map(|v| v * visible),
                    );
                } else {
                    gl.use_program(Some(self.programs.mix));
                    let rows = rune::Spring::new(0.30, 0.).sample(0., 0., 1., elapsed).0;
                    let keys = crate::view::TE_EASE.eval((elapsed / 0.15).min(1.));
                    gl.uniform_3_f32(
                        Some(&self.programs.progress),
                        keys,
                        rows,
                        20. + crate::view::SETTINGS_RAIL,
                    );
                }
                gl.active_texture(glow::TEXTURE2);
                gl.bind_texture(
                    glow::TEXTURE_2D,
                    Some(self.transition.prior.as_ref().unwrap().tex),
                );
                gl.active_texture(glow::TEXTURE3);
                gl.bind_texture(glow::TEXTURE_2D, Some(self.frame.tex));
                gl.disable(glow::BLEND);
                gl.draw_arrays(glow::TRIANGLES, 0, 3);
                gl.enable(glow::BLEND);
                gl.active_texture(glow::TEXTURE0);
            } else {
                self.transition.started = None;
                gl.bind_framebuffer(glow::READ_FRAMEBUFFER, Some(self.frame.fbo));
                gl.blit_framebuffer(
                    0,
                    0,
                    1280,
                    800,
                    0,
                    0,
                    1280,
                    800,
                    glow::COLOR_BUFFER_BIT,
                    glow::NEAREST,
                );
            }
            Ok(true)
        }
    }

    pub(super) fn sliding(&self) -> bool {
        self.transition.sheet.is_some() && self.animating()
    }

    pub(super) fn animating(&self) -> bool {
        self.transition.started.is_some()
    }

    unsafe fn sync_images(
        &mut self,
        gl: &Context,
        rt: &mut rune::Runtime<crate::app::State>,
    ) -> Result<(), String> {
        unsafe {
            for slot in self
                .images
                .drain(rt.images.pages.len().min(self.images.len())..)
            {
                gl.delete_texture(slot.tex);
            }
            while self.images.len() < rt.images.pages.len() {
                let tex = gl.create_texture()?;
                gl.active_texture(glow::TEXTURE1);
                gl.bind_texture(glow::TEXTURE_2D, Some(tex));
                for param in [glow::TEXTURE_MIN_FILTER, glow::TEXTURE_MAG_FILTER] {
                    gl.tex_parameter_i32(glow::TEXTURE_2D, param, glow::LINEAR as i32);
                }
                self.images.push(ImageTex {
                    tex,
                    width: 0,
                    height: 0,
                    content_gen: 0,
                });
            }
            for (idx, page) in rt.images.pages.iter_mut().enumerate() {
                if page.width == 0 || page.height == 0 {
                    continue;
                }
                let slot = &mut self.images[idx];
                let dirty_rows = page.dirty.take();
                if slot.content_gen == page.content_gen()
                    && slot.width == page.width
                    && slot.height == page.height
                    && dirty_rows.is_none()
                {
                    continue;
                }
                let expected = (page.width as usize) * (page.height as usize) * 4;
                if page.data().len() < expected {
                    return Err("Missing preview pixels".into());
                }
                gl.active_texture(glow::TEXTURE1);
                gl.bind_texture(glow::TEXTURE_2D, Some(slot.tex));
                if slot.width == page.width
                    && slot.height == page.height
                    && let Some((y0, y1)) = dirty_rows
                    && y0 < y1
                    && y1 <= page.height
                {
                    let offset = (y0 as usize) * (page.width as usize) * 4;
                    gl.tex_sub_image_2d(
                        glow::TEXTURE_2D,
                        0,
                        0,
                        y0 as i32,
                        page.width as i32,
                        (y1 - y0) as i32,
                        glow::RGBA,
                        glow::UNSIGNED_BYTE,
                        PixelUnpackData::Slice(Some(&page.data()[offset..])),
                    );
                } else {
                    gl.tex_image_2d(
                        glow::TEXTURE_2D,
                        0,
                        glow::RGBA8 as i32,
                        page.width as i32,
                        page.height as i32,
                        0,
                        glow::RGBA,
                        glow::UNSIGNED_BYTE,
                        PixelUnpackData::Slice(Some(page.data())),
                    );
                    slot.width = page.width;
                    slot.height = page.height;
                }
                slot.content_gen = page.content_gen();
                // Unchanged image geometry can reference newly uploaded pixels.
                // New or moved images are also covered by normal scene damage.
                for target in self.targets() {
                    for item in &target.previous {
                        if item.kind() == Some(Kind::Image)
                            && item.params[0] as usize == idx
                            && dirty_rows.is_none_or(|(lo, hi)| {
                                item.uv[1] < hi as f32 && item.uv[1] + item.uv[3] > lo as f32
                            })
                        {
                            mark(item, &mut target.image_damage);
                        }
                    }
                }
            }
            gl.active_texture(glow::TEXTURE0);
            Ok(())
        }
    }

    unsafe fn sync_atlases(
        &mut self,
        gl: &Context,
        rt: &mut rune::Runtime<crate::app::State>,
    ) -> Result<(), String> {
        unsafe {
            self.sync_images(gl, rt)?;
            let atlas = &mut rt.text.atlas;
            let masks = &mut self.programs.masks;
            for tex in masks.drain(masks.len().min(atlas.page_count())..) {
                gl.delete_texture(tex);
            }
            while masks.len() < atlas.page_count() {
                let tex = gl.create_texture()?;
                gl.bind_texture(glow::TEXTURE_2D, Some(tex));
                for param in [glow::TEXTURE_MIN_FILTER, glow::TEXTURE_MAG_FILTER] {
                    gl.tex_parameter_i32(glow::TEXTURE_2D, param, glow::LINEAR as i32);
                }
                gl.tex_storage_2d(
                    glow::TEXTURE_2D,
                    1,
                    glow::R8,
                    ATLAS_SIZE as i32,
                    ATLAS_SIZE as i32,
                );
                masks.push(tex);
            }
            for (page, &tex) in masks.iter().enumerate() {
                let Some((x, y, right, bottom)) = atlas.take_dirty_rect(page) else {
                    continue;
                };
                let data = atlas
                    .page_data(page)
                    .filter(|data| data.len() >= (bottom * ATLAS_SIZE) as usize)
                    .ok_or("Missing glyph pixels")?;
                gl.bind_texture(glow::TEXTURE_2D, Some(tex));
                gl.pixel_store_i32(glow::UNPACK_ROW_LENGTH, ATLAS_SIZE as i32);
                gl.tex_sub_image_2d(
                    glow::TEXTURE_2D,
                    0,
                    x as i32,
                    y as i32,
                    (right - x) as i32,
                    (bottom - y) as i32,
                    glow::RED,
                    glow::UNSIGNED_BYTE,
                    PixelUnpackData::Slice(Some(&data[(y * ATLAS_SIZE + x) as usize..])),
                );
                gl.pixel_store_i32(glow::UNPACK_ROW_LENGTH, 0);
                atlas.rows_uploaded(page, (y, bottom));
            }
            // Appending new masks leaves existing glyphs valid. Recycling a page does not.
            if self.resets != atlas.resets() {
                self.invalidate();
                self.resets = atlas.resets();
            }
            Ok(())
        }
    }

    unsafe fn draw(
        &mut self,
        gl: &Context,
        mut items: &[Instance],
        clear: [f32; 4],
    ) -> Result<bool, String> {
        unsafe {
            gl.bind_framebuffer(glow::FRAMEBUFFER, Some(self.frame.fbo));
            let mut has_layers = false;
            for item in items {
                let kind = item.kind();
                if matches!(kind, Some(Kind::Layer | Kind::LayerEnd)) {
                    has_layers = true;
                }
                if !matches!(
                    kind,
                    Some(
                        Kind::Rect
                            | Kind::Shadow
                            | Kind::Glyph
                            | Kind::Inset
                            | Kind::Gradient
                            | Kind::Segment
                            | Kind::Triangle
                            | Kind::Image
                            | Kind::Layer
                            | Kind::LayerEnd
                            | Kind::Dashed
                    )
                ) {
                    return Err(format!("Unsupported panel instance: {item:?}"));
                }
            }

            let [r, g, b, a] = clear;

            if let Some(first) = items.first()
                && first.kind() == Some(Kind::Rect)
                && first.rect == [0., 0., 1280., 800.]
                && first.radii == [0.; 4]
                && first.fill == [r, g, b, a]
                && first.params[0] <= 0.
            {
                items = &items[1..];
            }

            let valid = !has_layers && self.frame.clear == Some(clear);
            self.damage.clear();
            self.damage.append(&mut self.frame.image_damage);
            if valid {
                differences(&self.frame.previous, items, &mut self.damage);
                if self.damage.is_empty() {
                    return Ok(false);
                }
            }
            let area: f32 = self.damage.iter().map(|d| (d.2 - d.0) * (d.3 - d.1)).sum();
            // Adjacent scroll columns typically differ only by a small gutter.
            // One scissored clear avoids drawing an extra background per column.
            if let [a, b] = self.damage.as_slice() {
                let both = Bounds(a.0.min(b.0), a.1.min(b.1), a.2.max(b.2), a.3.max(b.3));
                if (both.2 - both.0) * (both.3 - both.1) <= area * 1.1 {
                    self.damage.clear();
                    self.damage.push(both);
                }
            }
            if has_layers
                || !valid
                || (self.damage.len() > 1 && items.iter().any(|i| i.fade != [0; 4]))
                || area > 1280. * 800. * 0.5
            {
                gl.bind_framebuffer(glow::FRAMEBUFFER, Some(self.frame.fbo));
                gl.clear_color(r, g, b, a);
                gl.clear(glow::COLOR_BUFFER_BIT);
                if has_layers {
                    Programs::upload(gl, items);
                    self.paint_layered(gl, items)?;
                } else {
                    self.paint_region(gl, items, Bounds(0., 0., 1280., 800.));
                }
            } else if let &[Bounds(l, t, right, bottom)] = self.damage.as_slice() {
                // A single patch (especially scrolling) can use hardware clipping.
                // Keep Rune's original clip coordinates for fades and rounded clips.
                gl.enable(glow::SCISSOR_TEST);
                gl.scissor(
                    l as i32,
                    800 - bottom as i32,
                    (right - l) as i32,
                    (bottom - t) as i32,
                );
                gl.clear_color(r, g, b, a);
                gl.clear(glow::COLOR_BUFFER_BIT);
                self.paint_region(gl, items, Bounds(l, t, right, bottom));
                gl.disable(glow::SCISSOR_TEST);
            } else {
                self.batch.clear();
                for &Bounds(x, y, right, bottom) in &self.damage {
                    let mut background: Instance = bytemuck::Zeroable::zeroed();
                    background.rect = [x, y, right - x, bottom - y];
                    background.clip = [x, y, right, bottom];
                    background.fill = clear;
                    self.batch.push(background);
                }
                // Calculate coverage once per primitive, preserving painter order in each patch.
                for item in items {
                    let Some(Bounds(x, y, right, bottom)) = bounds(item) else {
                        continue;
                    };
                    for &Bounds(l, t, r, b) in &self.damage {
                        if x < r && right > l && y < b && bottom > t {
                            let [cl, ct, cr, cb] = item.clip;
                            self.batch.push(Instance {
                                clip: [l.max(cl), t.max(ct), r.min(cr), b.min(cb)],
                                ..*item
                            });
                        }
                    }
                }
                Programs::upload(gl, &self.batch);
                // Clear damaged pixels to transparent before redrawing sheet content.
                let count = self.damage.len();
                gl.disable(glow::BLEND);
                self.programs
                    .paint(gl, &self.batch[..count], 0, &self.images);
                gl.enable(glow::BLEND);
                self.programs
                    .paint(gl, &self.batch[count..], count, &self.images);
            }
            self.frame.clear = if has_layers { None } else { Some(clear) };
            self.frame.previous.clear();
            self.frame.previous.extend_from_slice(items);
        }
        Ok(true)
    }

    // Give each 16 px tile a monotonically increasing draw order. A shape
    // must follow every shape sharing a tile, but disjoint keys can batch
    // their faces, highlights and labels. Equal ranks retain input order.
    unsafe fn paint_region(&mut self, gl: &Context, items: &[Instance], region: Bounds) {
        let mut tiles = [[0u32; 80]; 50];
        self.order.clear();
        for (index, item) in items.iter().enumerate() {
            let Some(Bounds(x, y, r, b)) = bounds(item) else {
                continue;
            };
            if x >= region.2 || r <= region.0 || y >= region.3 || b <= region.1 {
                continue;
            }
            let rows = &mut tiles[y as usize / 16..(b as usize).div_ceil(16)];
            let columns = x as usize / 16..(r as usize).div_ceil(16);
            let mut last = 0;
            for row in rows.iter() {
                for &rank in &row[columns.clone()] {
                    last = last.max(rank);
                }
            }
            // The low four bits group primitives by material within a pass.
            let material = match item.kind().unwrap() {
                Kind::Rect if item.params[0] > 0. => 4,
                Kind::Glyph => 15,
                kind => kind.as_u8() as u32,
            };
            let mut rank = (last & !15) | material;
            if rank < last {
                rank += 16;
            }
            for row in rows {
                row[columns.clone()].fill(rank);
            }
            self.order.push((rank, index));
        }
        self.order.sort_unstable();
        self.batch.clear();
        self.batch.extend(self.order.iter().map(|&(_, i)| items[i]));
        unsafe {
            Programs::upload(gl, &self.batch);
            self.programs.paint(gl, &self.batch, 0, &self.images);
        }
    }

    unsafe fn paint_layered(&mut self, gl: &Context, items: &[Instance]) -> Result<(), String> {
        unsafe {
            let mut stack: Vec<usize> = Vec::new();
            let mut run_start = 0usize;
            for (idx, item) in items.iter().enumerate() {
                match item.kind() {
                    Some(Kind::Layer) => {
                        self.programs
                            .paint(gl, &items[run_start..idx], run_start, &self.images);
                        let depth = stack.len();
                        if self.layers.len() == depth {
                            self.layers.push(Target::new(gl)?);
                        }
                        let slot = depth;
                        // The previous composite may still sample this target on unit 1.
                        gl.active_texture(glow::TEXTURE1);
                        gl.bind_texture(glow::TEXTURE_2D, None);
                        gl.active_texture(glow::TEXTURE0);
                        let fbo = self.layers[slot].fbo;
                        gl.bind_framebuffer(glow::FRAMEBUFFER, Some(fbo));
                        if let Some(Bounds(l, t, r, b)) = bounds(item) {
                            gl.enable(glow::SCISSOR_TEST);
                            gl.scissor(
                                l as i32,
                                (800. - b).max(0.) as i32,
                                (r - l).max(0.) as i32,
                                (b - t).max(0.) as i32,
                            );
                        }
                        gl.clear_color(0., 0., 0., 0.);
                        gl.clear(glow::COLOR_BUFFER_BIT);
                        gl.disable(glow::SCISSOR_TEST);
                        stack.push(idx);
                        run_start = idx + 1;
                    }
                    Some(Kind::LayerEnd) => {
                        self.programs
                            .paint(gl, &items[run_start..idx], run_start, &self.images);
                        if let Some(active) = stack.pop() {
                            let depth = stack.len();
                            let parent = if depth == 0 {
                                self.frame.fbo
                            } else {
                                self.layers[depth - 1].fbo
                            };
                            gl.bind_framebuffer(glow::FRAMEBUFFER, Some(parent));
                            let tex = self.layers[depth].tex;
                            gl.active_texture(glow::TEXTURE1);
                            gl.bind_texture(glow::TEXTURE_2D, Some(tex));
                            if items[active].layer_blend() == Blend::PlusLighter {
                                gl.blend_func(glow::ONE, glow::ONE);
                            }
                            self.programs
                                .paint(gl, &items[active..=active], active, &self.images);
                            if items[active].layer_blend() == Blend::PlusLighter {
                                gl.blend_func(glow::ONE, glow::ONE_MINUS_SRC_ALPHA);
                            }
                            gl.active_texture(glow::TEXTURE0);
                        }
                        run_start = idx + 1;
                    }
                    _ => {}
                }
            }
            self.programs
                .paint(gl, &items[run_start..], run_start, &self.images);
            gl.bind_framebuffer(glow::FRAMEBUFFER, Some(self.frame.fbo));
            Ok(())
        }
    }
}

#[derive(Clone, Copy)]
struct Bounds(f32, f32, f32, f32);

fn bounds(item: &Instance) -> Option<Bounds> {
    let [x0, y0, x1, y1] = item.quad_bounds()?;
    let [l, t, r, b] = item.clip;
    let left = x0.max(l).max(0.);
    let top = y0.max(t).max(0.);
    let right = x1.min(r).min(1280.);
    let bottom = y1.min(b).min(800.);
    (left < right && top < bottom).then_some(Bounds(
        left.floor(),
        top.floor(),
        right.ceil(),
        bottom.ceil(),
    ))
}

fn mark(item: &Instance, damage: &mut Vec<Bounds>) {
    let Some(mut region) = bounds(item) else {
        return;
    };
    // Merge touching boxes, restarting when the union reaches another box.
    while let Some(i) = damage
        .iter()
        .position(|d| region.0 <= d.2 && region.1 <= d.3 && region.2 >= d.0 && region.3 >= d.1)
    {
        let d = damage.swap_remove(i);
        region = Bounds(
            region.0.min(d.0),
            region.1.min(d.1),
            region.2.max(d.2),
            region.3.max(d.3),
        );
    }
    damage.push(region);
}

fn differences(mut old: &[Instance], mut new: &[Instance], damage: &mut Vec<Bounds>) {
    let same = |a: &Instance, b: &Instance| bytemuck::bytes_of(a) == bytemuck::bytes_of(b);
    while let (Some(a), Some(b)) = (old.last(), new.last()) {
        if !same(a, b) {
            break;
        }
        old = &old[..old.len() - 1];
        new = &new[..new.len() - 1];
    }
    while let (Some(a), Some(b)) = (old.first(), new.first()) {
        if same(a, b) {
            old = &old[1..];
            new = &new[1..];
            continue;
        }
        // Resynchronize after short text insertions or removals. A missed
        // match just causes more repainting.
        let distance = |items: &[Instance], wanted: &Instance| {
            items[1..]
                .iter()
                .take(8)
                .position(|i| same(i, wanted))
                .unwrap_or(8)
        };
        let skip_old = distance(old, b);
        let skip_new = distance(new, a);
        if skip_old < skip_new {
            mark(a, damage);
            old = &old[1..];
        } else if skip_new < skip_old {
            mark(b, damage);
            new = &new[1..];
        } else {
            mark(a, damage);
            mark(b, damage);
            old = &old[1..];
            new = &new[1..];
        }
    }
    for item in old.iter().chain(new) {
        mark(item, damage);
    }
}
