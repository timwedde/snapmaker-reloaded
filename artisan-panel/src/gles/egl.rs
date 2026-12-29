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
    frame: glow::Framebuffer,
}

// Own each handle as soon as it is created, including during failed setup.
struct Native {
    display: egl::Display,
    surface: Option<egl::Surface>,
    context: Option<egl::Context>,
    library: *mut c_void,
    owns_display: bool,
}

impl Egl {
    /// The ANativeWindow must stay valid and exclusive to this render thread.
    pub(super) unsafe fn new(window: Option<*mut c_void>) -> Result<Self, String> {
        let display = unsafe { API.get_display(egl::DEFAULT_DISPLAY) }.ok_or("No EGL display")?;
        // The window owns the display. Its worker is joined before window teardown.
        if window.is_some() {
            API.initialize(display).map_err(error)?;
        }
        let mut native = Native {
            display,
            surface: None,
            context: None,
            library: std::ptr::null_mut(),
            owns_display: window.is_some(),
        };
        #[rustfmt::skip]
        let attributes = [
            egl::SURFACE_TYPE, if window.is_some() {egl::WINDOW_BIT} else {egl::PBUFFER_BIT},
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
            match window {
                Some(ptr) => unsafe {
                    API.create_window_surface(display, config, ptr.cast(), None)
                },
                None => API.create_pbuffer_surface(
                    display,
                    config,
                    &[egl::WIDTH, 1, egl::HEIGHT, 1, egl::NONE],
                ),
            }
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
        // A window back buffer can lose its contents between sparse UI updates.
        // Keep one known frame for incremental drawing in both benchmark modes.
        let frame = unsafe {
            let frame = gl.create_framebuffer()?;
            gl.bind_framebuffer(glow::FRAMEBUFFER, Some(frame));
            let color = gl.create_renderbuffer()?;
            gl.bind_renderbuffer(glow::RENDERBUFFER, Some(color));
            gl.renderbuffer_storage(glow::RENDERBUFFER, glow::RGBA8, WIDTH, HEIGHT);
            gl.framebuffer_renderbuffer(
                glow::FRAMEBUFFER,
                glow::COLOR_ATTACHMENT0,
                glow::RENDERBUFFER,
                Some(color),
            );
            if gl.check_framebuffer_status(glow::FRAMEBUFFER) != glow::FRAMEBUFFER_COMPLETE {
                return Err("Incomplete frame buffer".into());
            }
            frame
        };
        Ok(Self { gl, native, frame })
    }

    pub(super) fn swap(&self) -> Result<(), String> {
        unsafe {
            self.gl.bind_framebuffer(glow::DRAW_FRAMEBUFFER, None);
            self.gl.blit_framebuffer(
                0,
                0,
                WIDTH,
                HEIGHT,
                0,
                0,
                WIDTH,
                HEIGHT,
                glow::COLOR_BUFFER_BIT,
                glow::NEAREST,
            );
            self.gl
                .bind_framebuffer(glow::DRAW_FRAMEBUFFER, Some(self.frame));
        }
        API.swap_buffers(self.native.display, self.native.surface.unwrap())
            .map_err(error)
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
        if self.owns_display {
            let _ = API.terminate(self.display);
        }
        if !self.library.is_null() {
            unsafe {
                libc::dlclose(self.library);
            }
        }
    }
}
