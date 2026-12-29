//! GLES 3 painter for the fixed dashboard. The benchmark owns a dedicated
//! context, so bindings stay live and context teardown releases all GL objects.
use glow::{Context, HasContext, PixelUnpackData};
use rune_paint::{Instance, Kind};
use rune_text::ATLAS_SIZE;

pub(super) struct Painter {
    image_gen: Option<u64>,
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
            Ok(Self { image_gen: None })
        }
    }

    pub(super) unsafe fn draw(
        &mut self,
        gl: &Context,
        rt: &mut rune::Runtime<crate::app::State>,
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
            gl.clear_color(r, g, b, a);
            gl.clear(glow::COLOR_BUFFER_BIT);
            let mut items = rt.instances.as_slice();
            if let Some(first) = items.first()
                && first.kind() == Some(Kind::Rect)
                && first.rect == [0., 0., 1280., 800.]
                && first.radii == [0.; 4]
                && first.fill == [r, g, b, a]
            {
                items = &items[1..];
            }
            gl.buffer_data_u8_slice(
                glow::ARRAY_BUFFER,
                bytemuck::cast_slice(items),
                glow::STREAM_DRAW,
            );
            gl.draw_arrays_instanced(glow::TRIANGLE_STRIP, 0, 4, items.len() as i32);
        }
        Ok(())
    }
}
