use super::*;
use std::f32::consts::TAU;

const W: f32 = 680.;
const H: f32 = 580.;
const HALF: f32 = 184.;

impl Heights<'_> {
    pub(super) fn surface(&self, [yaw, tilt]: [f32; 2]) -> El {
        let Mesh { nx, ny, heights } = self.mesh;
        let (sin, cos) = yaw.sin_cos();
        let (rise, run) = tilt.sin_cos();
        // Rotate about the mesh centre, then drop camera depth. The entire
        // bounding cylinder fits at every angle, so no per-frame resizing.
        let project = |x: f32, y: f32, z: f32| {
            let depth = x * sin + y * cos;
            [W / 2. + x * cos - y * sin, H / 2. - depth * rise - z * run]
        };
        let mid = (self.low + self.high) * 0.5;
        let scale = 120. / (self.high - self.low).max(0.05);
        let mut shape = Shape::new().view_box(W, H);
        let mut vertices = Vec::with_capacity(heights.len());
        for (i, &height) in heights.iter().enumerate() {
            let x = HALF * (2. * (i % nx) as f32 / (nx - 1) as f32 - 1.);
            let y = HALF * (2. * (i / nx) as f32 / (ny - 1) as f32 - 1.);
            let base = project(x, y, -80.);
            let point = project(x, y, (height - mid) * scale);
            vertices.push((point, base, c(self.color(height))));
            shape = shape.line(base, point, 1.5, LineCap::Round, c(0x363c46));
            for prev in [(i % nx > 0).then(|| i - 1), (i >= *nx).then(|| i - nx)]
                .into_iter()
                .flatten()
            {
                shape = shape.line(vertices[prev].1, base, 1.5, LineCap::Round, c(0x323944));
            }
        }

        // A height field has one sample per XY position. Walk both grid axes
        // far-to-near so opaque nearer faces cover hidden edges, even on steep slopes.
        // Keep the triangulation fixed. Inside each cell the camera direction
        // projected onto the diagonal normal determines which half is farther.
        let upper_first = sin * (nx - 1) as f32 + cos * (ny - 1) as f32 > 0.;
        for row in 0..ny - 1 {
            let y = if cos > 0. { ny - 2 - row } else { row };
            for col in 0..nx - 1 {
                let x = if sin > 0. { nx - 2 - col } else { col };
                let a = y * nx + x;
                let b = a + 1;
                let d = a + nx;
                let e = d + 1;
                for i in if upper_first { [e, a] } else { [a, e] } {
                    let ink = c(self.color((heights[i] + heights[b] + heights[d]) / 3.));
                    let face = c(0x0b0c0e).mix(ink, 0.24);
                    shape = shape.triangles([i, b, d].map(|j| vertices[j].0), [face]);
                    let (p, _, color) = vertices[i];
                    for j in [b, d] {
                        let (q, _, other) = vertices[j];
                        let m = [(p[0] + q[0]) * 0.5, (p[1] + q[1]) * 0.5];
                        shape = shape.line(p, m, 3.5, LineCap::Round, color).line(
                            m,
                            q,
                            3.5,
                            LineCap::Round,
                            other,
                        );
                    }
                    for j in [i, b, d] {
                        let ([x, y], _, color) = vertices[j];
                        shape = shape.rounded_rect([x - 5., y - 5., 10., 10.], 5., color);
                    }
                }
            }
        }
        // Offset the marker along the projected front edge's outward normal.
        // Include the full height range so it clears the mesh even from behind.
        let len = (sin * rise).hypot(cos);
        let (dx, dy) = (sin * rise / len, cos / len);
        let offset = 80. * run * dy.abs() + 36. * dx.abs() + 14. * dy.abs() + 7.;
        let [x, y] = project(0., -HALF, 0.);
        let (x, y) = (x + dx * offset, y + dy * offset);
        el().size(W, H)
            .child(canvas(shape).size(W, H))
            .child(
                row()
                    .absolute(x - 36., y - 14.)
                    .size(72., 28.)
                    .radius(6.)
                    .fill(c(0x21262d))
                    .center()
                    .child(mono("FRONT", 14., 700., 0xf0f1f3)),
            )
            .key("bed-surface")
            .on_drag(|s: &mut State, drag: &mut rune::Drag, tx| {
                if drag.phase == rune::Phase::Down {
                    drag.data_xy = s.mesh_angles;
                }
                let [start, pitch] = drag.data_xy;
                s.mesh_angles = if drag.cancelled() {
                    drag.data_xy
                } else {
                    [
                        (start + TAU * drag.dx / W).rem_euclid(TAU),
                        (pitch + 2. * drag.dy / H).clamp(15f32.to_radians(), 75f32.to_radians()),
                    ]
                };
                tx.instant();
            })
    }
}
