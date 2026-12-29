//! GLES 3 painter for the fixed dashboard. The benchmark owns a dedicated
//! context, so bindings stay live and context teardown releases all GL objects.
use glow::{Context, HasContext, PixelUnpackData};
use rune_paint::{Instance, Kind};
use rune_text::ATLAS_SIZE;

pub(super) struct Painter {
    history: std::collections::VecDeque<Vec<Instance>>,
    clear: Option<[f32; 4]>,
    damage: Vec<Bounds>,
    batch: Vec<Instance>,
    image_gen: Option<u64>,
    resets: u64,
}

impl Painter {
    pub(super) unsafe fn new(gl: &Context) -> Result<Self, String> {
        unsafe {
            let program = gl.create_program()?;
            for (stage, source) in [
                (glow::VERTEX_SHADER, include_str!("panel.vert")),
                (glow::FRAGMENT_SHADER, include_str!("panel.frag")),
            ] {
                let shader = gl.create_shader(stage)?;
                gl.shader_source(shader, source);
                gl.compile_shader(shader);
                if !gl.get_shader_compile_status(shader) {
                    return Err(format!("Panel shader: {}", gl.get_shader_info_log(shader)));
                }
                gl.attach_shader(program, shader);
                gl.delete_shader(shader);
            }
            gl.link_program(program);
            if !gl.get_program_link_status(program) {
                return Err(format!("Panel link: {}", gl.get_program_info_log(program)));
            }
            gl.use_program(Some(program));
            gl.bind_vertex_array(Some(gl.create_vertex_array()?));
            gl.bind_buffer(glow::ARRAY_BUFFER, Some(gl.create_buffer()?));
            for loc in [0, 1, 2, 4, 5, 6] {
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
            gl.pixel_store_i32(glow::UNPACK_ALIGNMENT, 1);
            for (unit, name) in [(0, "masks"), (1, "preview")] {
                gl.active_texture(glow::TEXTURE0 + unit);
                gl.bind_texture(glow::TEXTURE_2D, Some(gl.create_texture()?));
                for param in [glow::TEXTURE_MIN_FILTER, glow::TEXTURE_MAG_FILTER] {
                    gl.tex_parameter_i32(glow::TEXTURE_2D, param, glow::LINEAR as i32);
                }
                gl.uniform_1_i32(gl.get_uniform_location(program, name).as_ref(), unit as i32);
            }
            gl.active_texture(glow::TEXTURE0);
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
                history: Default::default(),
                clear: None,
                damage: Vec::new(),
                batch: Vec::new(),
                image_gen: None,
                resets: 0,
            })
        }
    }

    pub(super) fn reset_history(&mut self) {
        self.history.clear();
    }

    pub(super) unsafe fn draw(
        &mut self,
        gl: &Context,
        rt: &mut rune::Runtime<crate::app::State>,
        age: usize,
    ) -> Result<(), String> {
        let atlas = &mut rt.text.atlas;
        if atlas.page_count() != 1 || rt.images.pages.len() != 1 {
            return Err("Panel expects one glyph page and one image page".into());
        }
        let page = &rt.images.pages[0];
        unsafe {
            if self.image_gen != Some(page.content_gen()) {
                if page.data().len() < (page.width * page.height * 4) as usize {
                    return Err("Missing preview pixels".into());
                }
                gl.active_texture(glow::TEXTURE1);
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
                self.clear = None;
                self.image_gen = Some(page.content_gen());
                gl.active_texture(glow::TEXTURE0);
            }
            if let Some((x, y, right, bottom)) = atlas.take_dirty_rect(0) {
                if atlas.data.len() < (bottom * ATLAS_SIZE) as usize {
                    return Err("Missing glyph pixels".into());
                }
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
            for item in &rt.instances {
                if item.spatial_id() != 0
                    || !matches!(
                        item.kind(),
                        Some(Kind::Rect | Kind::Glyph | Kind::Segment | Kind::Image)
                    )
                {
                    return Err(format!("Unsupported panel instance: {item:?}"));
                }
            }
            let [r, g, b, a] = rt.clear_color();

            let mut items = rt.instances.as_slice();
            if let Some(first) = items.first()
                && first.kind() == Some(Kind::Rect)
                && first.rect == [0., 0., 1280., 800.]
                && first.radii == [0.; 4]
                && first.fill == [r, g, b, a]
            {
                items = &items[1..];
            }

            let clear = [r, g, b, a];
            if self.clear != Some(clear) {
                self.history.clear();
                self.clear = Some(clear);
            }
            // Age 1 is the last submitted frame. A new or untracked buffer needs a full repaint.
            let previous = age.checked_sub(1).and_then(|i| self.history.get(i));
            self.damage.clear();
            if let Some(old) = previous {
                differences(old, items, &mut self.damage);
            }
            let area: f32 = self.damage.iter().map(|d| (d.2 - d.0) * (d.3 - d.1)).sum();
            if previous.is_none() || a != 1. || area > 1280. * 800. * 0.5 {
                gl.clear_color(r, g, b, a);
                gl.clear(glow::COLOR_BUFFER_BIT);
                paint(gl, items);
            } else if !self.damage.is_empty() {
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
                paint(gl, &self.batch);
            }
            // Four frames cover the Artisan's triple buffering. Older buffers redraw in full.
            let mut frame = if self.history.len() == 4 {
                self.history.pop_back().unwrap()
            } else {
                Vec::new()
            };
            frame.clear();
            frame.extend_from_slice(items);
            self.history.push_front(frame);
        }
        Ok(())
    }
}

unsafe fn paint(gl: &Context, items: &[Instance]) {
    unsafe {
        gl.buffer_data_u8_slice(
            glow::ARRAY_BUFFER,
            bytemuck::cast_slice(items),
            glow::STREAM_DRAW,
        );
        gl.draw_arrays_instanced(glow::TRIANGLE_STRIP, 0, 4, items.len() as i32);
    }
}

#[derive(Clone, Copy)]
struct Bounds(f32, f32, f32, f32);

fn bounds(item: &Instance) -> Option<Bounds> {
    let [x, y, w, h] = item.rect;
    let [l, t, r, b] = item.clip;
    let pad = if item.kind() == Some(Kind::Glyph) {
        0.
    } else {
        1.
    };
    let left = (x - pad).max(l).max(0.);
    let top = (y - pad).max(t).max(0.);
    let right = (x + w + pad).min(r).min(1280.);
    let bottom = (y + h + pad).min(b).min(800.);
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
