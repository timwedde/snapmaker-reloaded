use glow::HasContext;
use khronos_egl::{self as egl, API};
use std::ffi::c_void;

#[link(name = "EGL")]
unsafe extern "C" {}

const WIDTH: i32 = 1280;
const HEIGHT: i32 = 800;

pub(super) struct Egl {
    pub(super) gl: glow::Context,
    native: Native,
    has_buffer_age: bool,
    target: Option<(glow::Framebuffer, glow::Renderbuffer)>,
}

// Own each handle as soon as it is created, including during failed setup.
struct Native {
    display: egl::Display,
    surface: Option<egl::Surface>,
    context: Option<egl::Context>,
    library: *mut c_void,
}

impl Egl {
    /// The ANativeWindow must stay valid and exclusive to this render thread.
    pub(super) unsafe fn new(window: *mut c_void) -> Result<Self, String> {
        if window.is_null() {
            return Err("Missing ANativeWindow".into());
        }
        let display = unsafe { API.get_display(egl::DEFAULT_DISPLAY) }.ok_or("No EGL display")?;
        API.initialize(display).map_err(error)?;
        let mut native = Native {
            display,
            surface: None,
            context: None,
            library: std::ptr::null_mut(),
        };
        #[rustfmt::skip]
        let attributes = [
            egl::SURFACE_TYPE, egl::WINDOW_BIT,
            egl::RENDERABLE_TYPE, egl::OPENGL_ES3_BIT,
            egl::RED_SIZE, 8, egl::GREEN_SIZE, 8, egl::BLUE_SIZE, 8, egl::ALPHA_SIZE, 8,
            egl::NONE,
        ];
        let config = API
            .choose_first_config(display, &attributes)
            .map_err(error)?
            .ok_or("No GLES3 RGBA8 window config")?;
        native.context = Some(
            API.create_context(
                display,
                config,
                None,
                &[egl::CONTEXT_CLIENT_VERSION, 3, egl::NONE],
            )
            .map_err(error)?,
        );
        native.surface = Some(
            unsafe { API.create_window_surface(display, config, window.cast(), None) }
                .map_err(error)?,
        );
        API.make_current(display, native.surface, native.surface, native.context)
            .map_err(error)?;

        // Android's eglGetProcAddress may only expose extension functions.
        native.library = unsafe { libc::dlopen(c"libGLESv3.so".as_ptr(), libc::RTLD_NOW) };
        if native.library.is_null() {
            return Err("Cannot load libGLESv3.so".into());
        }
        let gl = unsafe {
            glow::Context::from_loader_function_cstr(|name| {
                let function = libc::dlsym(native.library, name.as_ptr());
                if !function.is_null() {
                    return function.cast_const();
                }
                API.get_proc_address(name.to_str().unwrap())
                    .map_or(std::ptr::null(), |f| f as *const c_void)
            })
        };
        let extensions = API
            .query_string(Some(display), egl::EXTENSIONS)
            .map_err(error)?;
        let has_buffer_age = extensions
            .to_bytes()
            .split(|b| *b == b' ')
            .any(|name| matches!(name, b"EGL_KHR_partial_update" | b"EGL_EXT_buffer_age"));
        Ok(Self {
            has_buffer_age,
            gl,
            native,
            target: None,
        })
    }

    pub(super) fn age(&self) -> usize {
        const EGL_BUFFER_AGE_KHR: i32 = 0x313d;
        if !self.has_buffer_age {
            return 0;
        }
        API.query_surface(
            self.native.display,
            self.native.surface.unwrap(),
            EGL_BUFFER_AGE_KHR,
        )
        .unwrap_or(0) as usize
    }

    pub(super) fn swap(&self) -> Result<(), String> {
        API.swap_buffers(self.native.display, self.native.surface.unwrap())
            .map_err(error)
    }

    pub(super) fn offscreen(&mut self) -> Result<(), String> {
        let gl = &self.gl;
        unsafe {
            if let Some((framebuffer, _)) = self.target {
                gl.bind_framebuffer(glow::FRAMEBUFFER, Some(framebuffer));
            } else {
                let framebuffer = gl.create_framebuffer()?;
                let color = gl
                    .create_renderbuffer()
                    .inspect_err(|_| gl.delete_framebuffer(framebuffer))?;
                gl.bind_framebuffer(glow::FRAMEBUFFER, Some(framebuffer));
                gl.bind_renderbuffer(glow::RENDERBUFFER, Some(color));
                gl.renderbuffer_storage(glow::RENDERBUFFER, glow::RGBA8, WIDTH, HEIGHT);
                gl.framebuffer_renderbuffer(
                    glow::FRAMEBUFFER,
                    glow::COLOR_ATTACHMENT0,
                    glow::RENDERBUFFER,
                    Some(color),
                );
                gl.bind_renderbuffer(glow::RENDERBUFFER, None);
                let status = gl.check_framebuffer_status(glow::FRAMEBUFFER);
                if status != glow::FRAMEBUFFER_COMPLETE {
                    gl.delete_framebuffer(framebuffer);
                    gl.delete_renderbuffer(color);
                    return Err(format!("Incomplete GLES framebuffer {status:#x}"));
                }
                self.target = Some((framebuffer, color));
            }
            gl.viewport(0, 0, WIDTH, HEIGHT);
        }
        Ok(())
    }

    pub(super) fn onscreen(&mut self) -> Result<(), String> {
        unsafe {
            self.gl.bind_framebuffer(glow::FRAMEBUFFER, None);
            self.gl.viewport(0, 0, WIDTH, HEIGHT);
        }
        Ok(())
    }
}

fn error(e: egl::Error) -> String {
    format!("EGL {e}")
}

impl Drop for Native {
    fn drop(&mut self) {
        if let Some(context) = self.context {
            if API.get_current_context() == Some(context) {
                let _ = API.make_current(self.display, None, None, None);
            }
            // Destroying the unshared context also releases its framebuffer and color buffer.
            let _ = API.destroy_context(self.display, context);
        }
        if let Some(surface) = self.surface {
            let _ = API.destroy_surface(self.display, surface);
        }
        let _ = API.terminate(self.display);
        if !self.library.is_null() {
            unsafe {
                libc::dlclose(self.library);
            }
        }
    }
}
