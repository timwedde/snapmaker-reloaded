//! GLES 3 painter for Artisan Panel. Each surface owns a dedicated
//! context, so bindings stay live and context teardown releases all GL objects.
use glow::{Context, HasContext, PixelUnpackData};
use rune_paint::{Blend, Instance, KIND_LAYER, Kind, MAX_SPATIAL_NODES, SpatialNode};
use rune_text::ATLAS_SIZE;

struct ImageTex {
    tex: glow::Texture,
    width: u32,
    height: u32,
    content_gen: u64,
}

struct LayerTarget {
    fbo: glow::Framebuffer,
    tex: glow::Texture,
}

pub(super) struct Painter {
    programs: [glow::Program; 2],
    previous: Vec<Instance>,
    clear: Option<[f32; 4]>,
    damage: Vec<Bounds>,
    batch: Vec<Instance>,
    images: Vec<ImageTex>,
    layers: Vec<LayerTarget>,
    spatial_ubo: glow::Buffer,
    spatial_table: Vec<SpatialNode>,
    spatial_prev: Vec<SpatialNode>,
    resets: u64,
}

impl Painter {
    unsafe fn program(gl: &Context, full_shader: bool) -> Result<glow::Program, String> {
        unsafe {
            let program = gl.create_program()?;
            for (stage, source) in [
                (glow::VERTEX_SHADER, include_str!("panel.vert")),
                (glow::FRAGMENT_SHADER, include_str!("panel.frag")),
            ] {
                let shader = gl.create_shader(stage)?;
                let defines = if full_shader { "#define FULL_SHADER 1" } else { "" };
                gl.shader_source(shader, &source.replacen("// CLIP_MODE", defines, 1));
                gl.compile_shader(shader);
                if !gl.get_shader_compile_status(shader) {
                    return Err(format!("Panel shader: {}", gl.get_shader_info_log(shader)));
                }
                gl.attach_shader(program, shader);
                gl.delete_shader(shader);
            }
            gl.link_program(program);
            if !gl.get_program_link_status(program) {
                return Err(format!("Panel link: {}", gl.get_program_link_status(program)));
            }
            gl.use_program(Some(program));
            if let Some(block) = gl.get_uniform_block_index(program, "SpatialTable") {
                gl.uniform_block_binding(program, block, 0);
            }
            gl.uniform_1_i32(gl.get_uniform_location(program, "masks").as_ref(), 0);
            gl.uniform_1_i32(gl.get_uniform_location(program, "preview").as_ref(), 1);
            Ok(program)
        }
    }

    pub(super) unsafe fn new(gl: &Context) -> Result<Self, String> {
        unsafe {
            let programs = [Self::program(gl, false)?, Self::program(gl, true)?];
            gl.bind_vertex_array(Some(gl.create_vertex_array()?));
            gl.bind_buffer(glow::ARRAY_BUFFER, Some(gl.create_buffer()?));
            for loc in [0, 1, 2, 3, 4, 5, 6] {
                gl.enable_vertex_attrib_array(loc);
                gl.vertex_attrib_pointer_f32(
                    loc,
                    4,
                    glow::FLOAT,
                    false,
                    size_of::<Instance>() as i32,
                    loc as i32 * 16,
                );
                gl.vertex_attrib_divisor(loc, 1);
            }
            gl.enable_vertex_attrib_array(7);
            gl.vertex_attrib_pointer_i32(
                7,
                4,
                glow::UNSIGNED_INT,
                size_of::<Instance>() as i32,
                7 * 16,
            );
            gl.vertex_attrib_divisor(7, 1);
            let spatial_ubo = gl.create_buffer()?;
            let spatial_table = vec![SpatialNode::IDENTITY; MAX_SPATIAL_NODES];
            gl.bind_buffer(glow::UNIFORM_BUFFER, Some(spatial_ubo));
            gl.buffer_data_u8_slice(
                glow::UNIFORM_BUFFER,
                bytemuck::cast_slice(&spatial_table),
                glow::DYNAMIC_DRAW,
            );
            gl.bind_buffer_base(glow::UNIFORM_BUFFER, 0, Some(spatial_ubo));
            gl.pixel_store_i32(glow::UNPACK_ALIGNMENT, 1);
            gl.active_texture(glow::TEXTURE0);
            gl.bind_texture(glow::TEXTURE_2D, Some(gl.create_texture()?));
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
            gl.viewport(0, 0, 1280, 800);
            gl.enable(glow::BLEND);
            gl.blend_func(glow::ONE, glow::ONE_MINUS_SRC_ALPHA);
            Ok(Self {
                programs,
                previous: Vec::new(),
                clear: None,
                damage: Vec::new(),
                batch: Vec::new(),
                images: Vec::new(),
                layers: Vec::new(),
                spatial_ubo,
                spatial_table,
                spatial_prev: Vec::new(),
                resets: 0,
            })
        }
    }

    unsafe fn ensure_layer(&mut self, gl: &Context, depth: usize) -> Result<usize, String> {
        unsafe {
            while self.layers.len() <= depth {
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
                    gl.bind_framebuffer(glow::FRAMEBUFFER, None);
                    return Err("Incomplete offscreen layer framebuffer".into());
                }
                gl.bind_framebuffer(glow::FRAMEBUFFER, None);
                gl.active_texture(glow::TEXTURE0);
                self.layers.push(LayerTarget { fbo, tex });
            }
            Ok(depth)
        }
    }

    unsafe fn sync_images(
        &mut self,
        gl: &Context,
        rt: &mut rune::Runtime<crate::app::State>,
    ) -> Result<(), String> {
        unsafe {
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
                self.clear = None;
            }
            gl.active_texture(glow::TEXTURE0);
            Ok(())
        }
    }

    pub(super) unsafe fn draw(
        &mut self,
        gl: &Context,
        rt: &mut rune::Runtime<crate::app::State>,
    ) -> Result<bool, String> {
        let atlas = &mut rt.text.atlas;
        if atlas.page_count() > 1 {
            return Err(format!(
                "Expected at most one glyph atlas page, got {}",
                atlas.page_count()
            ));
        }
        unsafe {
            self.sync_images(gl, rt)?;
            let atlas = &mut rt.text.atlas;
            if let Some((x, y, right, bottom)) = atlas.take_dirty_rect(0) {
                if atlas.data.len() < (bottom * ATLAS_SIZE) as usize {
                    return Err("Missing glyph pixels".into());
                }
                gl.active_texture(glow::TEXTURE0);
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
                    PixelUnpackData::Slice(Some(&atlas.data[(y * ATLAS_SIZE + x) as usize..])),
                );
                gl.pixel_store_i32(glow::UNPACK_ROW_LENGTH, 0);
                atlas.rows_uploaded(0, (y, bottom));
            }
            // Appending new masks leaves existing glyphs valid. Recycling a page does not.
            if self.resets != atlas.resets() {
                self.clear = None;
                self.resets = atlas.resets();
            }
            let spatial_src = rt.spatial_nodes();
            if self.spatial_prev.as_slice() != spatial_src {
                let count = spatial_src.len().min(MAX_SPATIAL_NODES);
                self.spatial_table[..count].copy_from_slice(&spatial_src[..count]);
                for slot in &mut self.spatial_table[count..] {
                    *slot = SpatialNode::IDENTITY;
                }
                gl.bind_buffer(glow::UNIFORM_BUFFER, Some(self.spatial_ubo));
                gl.buffer_sub_data_u8_slice(
                    glow::UNIFORM_BUFFER,
                    0,
                    bytemuck::cast_slice(&self.spatial_table),
                );
                self.spatial_prev.clear();
                self.spatial_prev.extend_from_slice(spatial_src);
                self.clear = None;
            }
            // Avoid per-fragment spatial table lookups on ordinary rectangular clips.
            let mut full_shader = spatial_src.iter().any(|n| n.fade != [0; 4]);
            let mut has_layers = false;
            for item in &rt.instances {
                full_shader |= item.fade != [0; 4] || matches!(item.kind(), Some(Kind::Triangle | Kind::Dashed));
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
            gl.use_program(Some(self.programs[full_shader as usize]));
            let [r, g, b, a] = rt.clear_color();

            let mut items = rt.instances.as_slice();
            if let Some(first) = items.first()
                && first.kind() == Some(Kind::Rect)
                && first.rect == [0., 0., 1280., 800.]
                && first.radii == [0.; 4]
                && first.fill == [r, g, b, a]
                && first.params[0] <= 0.
            {
                items = &items[1..];
            }

            let clear = [r, g, b, a];
            let valid = !has_layers && self.clear == Some(clear);
            self.damage.clear();
            if valid {
                differences(&self.previous, items, &self.spatial_table, &mut self.damage);
                if self.damage.is_empty() {
                    return Ok(false);
                }
            }
            let area: f32 = self.damage.iter().map(|d| (d.2 - d.0) * (d.3 - d.1)).sum();
            if has_layers || !valid || a != 1. || area > 1280. * 800. * 0.5 {
                gl.bind_framebuffer(glow::FRAMEBUFFER, None);
                gl.clear_color(r, g, b, a);
                gl.clear(glow::COLOR_BUFFER_BIT);
                if has_layers {
                    self.paint_layered(gl, items)?;
                } else {
                    paint_flat(gl, items, &self.images);
                }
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
                    let Some(Bounds(x, y, right, bottom)) = bounds(item, &self.spatial_table)
                    else {
                        continue;
                    };
                    let off = spatial_offset(item, &self.spatial_table);
                    for &Bounds(l, t, r, b) in &self.damage {
                        if x < r && right > l && y < b && bottom > t {
                            let [cl, ct, cr, cb] = item.clip;
                            self.batch.push(Instance {
                                clip: [
                                    (l - off[0]).max(cl),
                                    (t - off[1]).max(ct),
                                    (r - off[0]).min(cr),
                                    (b - off[1]).min(cb),
                                ],
                                ..*item
                            });
                        }
                    }
                }
                paint_flat(gl, &self.batch, &self.images);
            }
            self.clear = if has_layers { None } else { Some(clear) };
            self.previous.clear();
            self.previous.extend_from_slice(items);
        }
        Ok(true)
    }

    unsafe fn paint_layered(&mut self, gl: &Context, items: &[Instance]) -> Result<(), String> {
        struct ActiveLayer {
            slot: usize,
            spec: Instance,
        }
        unsafe {
            let mut stack: Vec<ActiveLayer> = Vec::new();
            let mut run_start = 0usize;
            let flush = |gl: &Context, slice: &[Instance], images: &[ImageTex]| {
                if !slice.is_empty() {
                    paint_flat(gl, slice, images);
                }
            };
            for (idx, item) in items.iter().enumerate() {
                match item.kind() {
                    Some(Kind::Layer) => {
                        flush(gl, &items[run_start..idx], &self.images);
                        let depth = stack.len();
                        let slot = self.ensure_layer(gl, depth)?;
                        // The previous composite may still sample this target on unit 1.
                        gl.active_texture(glow::TEXTURE1);
                        gl.bind_texture(glow::TEXTURE_2D, None);
                        gl.active_texture(glow::TEXTURE0);
                        let fbo = self.layers[slot].fbo;
                        gl.bind_framebuffer(glow::FRAMEBUFFER, Some(fbo));
                        if let Some(Bounds(l, t, r, b)) = bounds(item, &self.spatial_table) {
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
                        stack.push(ActiveLayer { slot, spec: *item });
                        run_start = idx + 1;
                    }
                    Some(Kind::LayerEnd) => {
                        flush(gl, &items[run_start..idx], &self.images);
                        if let Some(active) = stack.pop() {
                            let parent_fbo = stack.last().map(|p| self.layers[p.slot].fbo);
                            gl.bind_framebuffer(glow::FRAMEBUFFER, parent_fbo);
                            let tex = self.layers[active.slot].tex;
                            gl.active_texture(glow::TEXTURE1);
                            gl.bind_texture(glow::TEXTURE_2D, Some(tex));
                            if active.spec.layer_blend() == Blend::PlusLighter {
                                gl.blend_func(glow::ONE, glow::ONE);
                            }
                            let mut quad: Instance = bytemuck::Zeroable::zeroed();
                            quad.rect = active.spec.rect;
                            quad.clip = active.spec.clip;
                            quad.fade = active.spec.fade;
                            quad.fill = [0., 0., 0., active.spec.fill[3]];
                            quad.params = [0., KIND_LAYER, 0., 0.];
                            quad = quad.with_spatial_id(active.spec.spatial_id());
                            paint_raw(gl, std::slice::from_ref(&quad));
                            if active.spec.layer_blend() == Blend::PlusLighter {
                                gl.blend_func(glow::ONE, glow::ONE_MINUS_SRC_ALPHA);
                            }
                            gl.active_texture(glow::TEXTURE0);
                        }
                        run_start = idx + 1;
                    }
                    _ => {}
                }
            }
            flush(gl, &items[run_start..], &self.images);
            gl.bind_framebuffer(glow::FRAMEBUFFER, None);
            Ok(())
        }
    }
}

unsafe fn paint_raw(gl: &Context, items: &[Instance]) {
    unsafe {
        gl.buffer_data_u8_slice(
            glow::ARRAY_BUFFER,
            bytemuck::cast_slice(items),
            glow::STREAM_DRAW,
        );
        gl.draw_arrays_instanced(glow::TRIANGLE_STRIP, 0, 4, items.len() as i32);
    }
}

unsafe fn paint_flat(gl: &Context, items: &[Instance], images: &[ImageTex]) {
    unsafe {
        let mut bound_page: Option<usize> = None;
        let mut start = 0usize;
        for (idx, item) in items.iter().enumerate() {
            if item.kind() == Some(Kind::Image) {
                let page = item.params[0].max(0.) as usize;
                if bound_page != Some(page) {
                    if idx > start {
                        paint_raw(gl, &items[start..idx]);
                        start = idx;
                    }
                    if let Some(slot) = images.get(page) {
                        gl.active_texture(glow::TEXTURE1);
                        gl.bind_texture(glow::TEXTURE_2D, Some(slot.tex));
                        gl.active_texture(glow::TEXTURE0);
                    }
                    bound_page = Some(page);
                }
            }
        }
        if start < items.len() {
            paint_raw(gl, &items[start..]);
        }
    }
}

#[derive(Clone, Copy)]
struct Bounds(f32, f32, f32, f32);

fn spatial_offset(item: &Instance, nodes: &[SpatialNode]) -> [f32; 2] {
    let sid = usize::from(item.spatial_id());
    if sid == 0 {
        [0., 0.]
    } else {
        nodes.get(sid).map_or([0., 0.], |n| n.offset)
    }
}

fn bounds(item: &Instance, nodes: &[SpatialNode]) -> Option<Bounds> {
    let [x, y, w, h] = item.rect;
    let [mut l, mut t, mut r, mut b] = item.clip;
    let sid = usize::from(item.spatial_id());
    let off = if sid != 0 {
        let mut cur = sid;
        let off = nodes.get(cur).map_or([0., 0.], |n| n.offset);
        l += off[0];
        t += off[1];
        r += off[0];
        b += off[1];
        for _ in 0..4 {
            let Some(sn) = nodes.get(cur) else { break };
            l = l.max(sn.clip[0]);
            t = t.max(sn.clip[1]);
            r = r.min(sn.clip[2]);
            b = b.min(sn.clip[3]);
            let parent = ((sn.meta >> 8) & 0xFF) as usize;
            if parent == 0 {
                break;
            }
            cur = parent;
        }
        off
    } else {
        [0., 0.]
    };
    let pad = match item.kind() {
        Some(Kind::Glyph) => 0.,
        Some(Kind::Shadow) => 1. + 3. * item.params[2],
        _ => 1.,
    };
    let left = (x + off[0] - pad).max(l).max(0.);
    let top = (y + off[1] - pad).max(t).max(0.);
    let right = (x + off[0] + w + pad).min(r).min(1280.);
    let bottom = (y + off[1] + h + pad).min(b).min(800.);
    (left < right && top < bottom).then_some(Bounds(
        left.floor(),
        top.floor(),
        right.ceil(),
        bottom.ceil(),
    ))
}

fn mark(item: &Instance, nodes: &[SpatialNode], damage: &mut Vec<Bounds>) {
    let Some(mut region) = bounds(item, nodes) else {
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

fn differences(
    mut old: &[Instance],
    mut new: &[Instance],
    nodes: &[SpatialNode],
    damage: &mut Vec<Bounds>,
) {
    let same = |a: &Instance, b: &Instance| bytemuck::bytes_of(a) == bytemuck::bytes_of(b);
    while let (Some(a), Some(b)) = (old.first(), new.first()) {
        if same(a, b) {
            old = &old[1..];
            new = &new[1..];
            continue;
        }
        // Resynchronize after short text insertions or removals. A missed
        // match just causes more repainting.
        let distance = |items: &[Instance], wanted: &Instance| {
            if wanted.kind() != Some(Kind::Glyph) {
                return 8;
            }
            items[1..]
                .iter()
                .take(8)
                .position(|i| same(i, wanted))
                .unwrap_or(8)
        };
        let skip_old = distance(old, b);
        let skip_new = distance(new, a);
        if skip_old < skip_new {
            mark(a, nodes, damage);
            old = &old[1..];
        } else if skip_new < skip_old {
            mark(b, nodes, damage);
            new = &new[1..];
        } else {
            mark(a, nodes, damage);
            mark(b, nodes, damage);
            old = &old[1..];
            new = &new[1..];
        }
    }
    for item in old.iter().chain(new) {
        mark(item, nodes, damage);
    }
}
