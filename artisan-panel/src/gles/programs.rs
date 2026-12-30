use super::draw::ImageTex;
use glow::{Context, HasContext};
use rune_paint::{Instance, Kind};

pub(super) struct Programs {
    pub(super) masks: Vec<glow::Texture>,
    full: glow::Program,
    rect: glow::Program,
    face: glow::Program,
    shadow: glow::Program,
    inset: glow::Program,
    segment: glow::Program,
    glyph: glow::Program,
    image: glow::Program,
    layer: glow::Program,
    pub(super) sheet: glow::Program,
    pub(super) offset: glow::UniformLocation,
    pub(super) dim: glow::UniformLocation,
    pub(super) mix: glow::Program,
    pub(super) progress: glow::UniformLocation,
}

impl Programs {
    unsafe fn program(gl: &Context, vertex: &str, fragment: &str) -> Result<glow::Program, String> {
        unsafe {
            let program = gl.create_program()?;
            for (stage, source) in [
                (glow::VERTEX_SHADER, vertex),
                (glow::FRAGMENT_SHADER, fragment),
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
            gl.uniform_1_i32(gl.get_uniform_location(program, "masks").as_ref(), 0);
            gl.uniform_1_i32(gl.get_uniform_location(program, "preview").as_ref(), 1);
            Ok(program)
        }
    }

    pub(super) unsafe fn new(gl: &Context) -> Result<Self, String> {
        unsafe {
            let build = |kind: &str| {
                Self::program(
                    gl,
                    include_str!("panel.vert"),
                    &include_str!("panel.frag").replacen("// CLIP_MODE", kind, 1),
                )
            };
            let sheet = Self::program(gl, include_str!("mix.vert"), include_str!("sheet.frag"))?;
            gl.uniform_1_i32(gl.get_uniform_location(sheet, "sheet").as_ref(), 2);
            gl.uniform_1_i32(gl.get_uniform_location(sheet, "base").as_ref(), 3);
            let mix = Self::program(gl, include_str!("mix.vert"), include_str!("mix.frag"))?;
            gl.uniform_1_i32(gl.get_uniform_location(mix, "previous").as_ref(), 2);
            gl.uniform_1_i32(gl.get_uniform_location(mix, "current").as_ref(), 3);
            Ok(Self {
                sheet,
                offset: gl
                    .get_uniform_location(sheet, "offset")
                    .ok_or("Missing sheet offset")?,
                dim: gl
                    .get_uniform_location(sheet, "dim")
                    .ok_or("Missing sheet dim")?,
                mix,
                progress: gl
                    .get_uniform_location(mix, "progress")
                    .ok_or("Missing mix uniform")?,
                masks: Vec::new(),
                full: build("#define FULL_SHADER")?,
                shadow: build("#define KIND 1.0")?,
                face: build("#define KIND 0.0\n#define FACE")?,
                rect: build("#define KIND 0.0")?,
                glyph: build("#define KIND 2.0")?,
                segment: build("#define KIND 5.0")?,
                inset: build("#define KIND 3.0")?,
                image: build("#define KIND 7.0")?,
                layer: build("#define KIND 8.0")?,
            })
        }
    }

    fn select(&self, item: &Instance) -> glow::Program {
        if item.fade != [0; 4] {
            return self.full;
        }
        match item.kind() {
            Some(Kind::Rect) if item.params[0] <= 0. && item.params[2] <= 0.5 => self.face,
            Some(Kind::Rect) => self.rect,
            Some(Kind::Shadow) => self.shadow,
            Some(Kind::Glyph) => self.glyph,
            Some(Kind::Segment) => self.segment,
            Some(Kind::Inset) => self.inset,
            Some(Kind::Image) => self.image,
            Some(Kind::Layer) => self.layer,
            _ => self.full,
        }
    }

    // Replacing a small STREAM_DRAW buffer between draws can lose earlier
    // instances on Adreno 308. Keep every run in one immutable upload per frame.
    pub(super) unsafe fn upload(gl: &Context, items: &[Instance]) {
        unsafe {
            gl.buffer_data_u8_slice(
                glow::ARRAY_BUFFER,
                bytemuck::cast_slice(items),
                glow::STREAM_DRAW,
            );
        }
    }

    pub(super) unsafe fn paint(
        &self,
        gl: &Context,
        items: &[Instance],
        mut first: usize,
        images: &[ImageTex],
    ) {
        unsafe {
            // Keep painter order. Only consecutive instances sharing a shader and image can batch.
            let key = |i: &Instance| {
                (
                    self.select(i),
                    i.kind() == Some(Kind::Inset),
                    (i.kind() == Some(Kind::Glyph)).then(|| i.params[2] as usize),
                    (i.kind() == Some(Kind::Image)).then(|| i.params[0] as usize),
                )
            };
            let mut bound_mask = None;
            for run in items.chunk_by(|a, b| key(a) == key(b)) {
                let (program, inset, glyph, page) = key(&run[0]);
                gl.use_program(Some(program));
                if glyph.is_some() && glyph != bound_mask {
                    gl.bind_texture(
                        glow::TEXTURE_2D,
                        glyph.and_then(|idx| self.masks.get(idx).copied()),
                    );
                    bound_mask = glyph;
                }
                if let Some(slot) = page.and_then(|idx| images.get(idx)) {
                    gl.active_texture(glow::TEXTURE1);
                    gl.bind_texture(glow::TEXTURE_2D, Some(slot.tex));
                    gl.active_texture(glow::TEXTURE0);
                }
                let stride = size_of::<Instance>() as i32;
                let offset = first as i32 * stride;
                for loc in 0..7 {
                    gl.vertex_attrib_pointer_f32(
                        loc,
                        4,
                        glow::FLOAT,
                        false,
                        stride,
                        offset + loc as i32 * 16,
                    );
                }
                gl.vertex_attrib_pointer_i32(7, 4, glow::UNSIGNED_INT, stride, offset + 7 * 16);
                first += run.len();
                let vertices = if inset { 10 } else { 4 };
                gl.draw_arrays_instanced(glow::TRIANGLE_STRIP, 0, vertices, run.len() as i32);
            }
        }
    }
}
