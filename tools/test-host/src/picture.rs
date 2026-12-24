//! The synthetic desktop: a window with a clock, a frame counter, a moving bar and the last input messages.

use font8x8::UnicodeFonts;
use openh264::formats::YUVSource;

#[derive(Clone, Copy)]
pub struct Color(u8, u8, u8);

impl Color {
    /// RGB to limited-range BT.709, which is what the hosts send
    pub const fn rgb(r: u8, g: u8, b: u8) -> Self {
        let (r, g, b) = (r as i32, g as i32, b as i32);
        let y = 16 + (47 * r + 157 * g + 16 * b + 128) / 256;
        let u = 128 + (-26 * r - 86 * g + 112 * b + 128) / 256;
        let v = 128 + (112 * r - 102 * g - 10 * b + 128) / 256;
        Self(y as u8, u as u8, v as u8)
    }
}

const DESKTOP: Color = Color::rgb(38, 66, 84);
const PANEL: Color = Color::rgb(245, 246, 248);
const TITLE: Color = Color::rgb(214, 220, 226);
const INK: Color = Color::rgb(24, 28, 34);
const SOFT: Color = Color::rgb(110, 120, 132);
const ACCENT: Color = Color::rgb(230, 120, 40);
const WHITE: Color = Color::rgb(255, 255, 255);

#[derive(Clone)]
pub struct Picture {
    width: usize,
    height: usize,
    y: Vec<u8>,
    u: Vec<u8>,
    v: Vec<u8>,
}

impl YUVSource for Picture {
    fn dimensions(&self) -> (usize, usize) {
        (self.width, self.height)
    }
    fn strides(&self) -> (usize, usize, usize) {
        (self.width, self.width / 2, self.width / 2)
    }
    fn y(&self) -> &[u8] {
        &self.y
    }
    fn u(&self) -> &[u8] {
        &self.u
    }
    fn v(&self) -> &[u8] {
        &self.v
    }
}

pub struct Scene<'a> {
    pub frame: u64,
    /// `None` leaves clock, counter and bar out: a picture that only changes with the input
    pub clock: Option<&'a str>,
    pub pointer: (f32, f32),
    pub button_down: bool,
    pub lines: &'a [String],
}

pub struct Painter {
    background: Picture,
}

impl Painter {
    pub fn new(width: usize, height: usize, title: &str) -> Self {
        let mut p = Picture {
            width,
            height,
            y: vec![DESKTOP.0; width * height],
            u: vec![DESKTOP.1; width * height / 4],
            v: vec![DESKTOP.2; width * height / 4],
        };
        let (x, y, w, h) = panel(width, height);
        p.fill(x, y, w, h, PANEL);
        p.fill(x, y, w, 36, TITLE);
        p.text(x + 14, y + 10, 2, title, INK);
        Self { background: p }
    }

    pub fn paint(&self, scene: &Scene<'_>) -> Picture {
        let mut p = self.background.clone();
        let (x, y, w, h) = panel(p.width, p.height);
        let mut top = y + 60;
        if let Some(clock) = scene.clock {
            p.text(x + 24, top, 6, clock, INK);
            p.text(x + 24, top + 60, 2, &format!("frame {}", scene.frame), SOFT);
            // One full crossing in 120 frames; a skipped or late frame shows as a jump
            let track = w - 48 - 60;
            let step = (scene.frame % 120) as usize * track / 120;
            p.fill(x + 24 + step, top + 92, 60, 16, ACCENT);
            top += 130;
        }
        p.text(x + 24, top, 2, "Input received", SOFT);
        let room = (y + h).saturating_sub(top + 30) / 22;
        for (i, line) in scene.lines.iter().rev().take(room).rev().enumerate() {
            p.text(x + 24, top + 26 + i * 22, 2, line, INK);
        }
        let px = (scene.pointer.0 * (p.width - 1) as f32) as usize;
        let py = (scene.pointer.1 * (p.height - 1) as f32) as usize;
        let color = if scene.button_down { ACCENT } else { WHITE };
        p.fill(px.saturating_sub(12), py.saturating_sub(1), 24, 3, color);
        p.fill(px.saturating_sub(1), py.saturating_sub(12), 3, 24, color);
        // Big and in the corner, so that a screen recording shows the moment a click takes effect
        if scene.button_down {
            p.fill(p.width - 160, 0, 160, 160, WHITE);
        }
        p
    }
}

fn panel(width: usize, height: usize) -> (usize, usize, usize, usize) {
    ((width / 8) & !1, (height / 10) & !1, (width * 3 / 4) & !1, (height * 4 / 5) & !1)
}

impl Picture {
    fn fill(&mut self, x: usize, y: usize, w: usize, h: usize, c: Color) {
        let (x1, y1) = ((x + w).min(self.width), (y + h).min(self.height));
        if x >= x1 || y >= y1 {
            return;
        }
        for row in y..y1 {
            self.y[row * self.width + x..row * self.width + x1].fill(c.0);
        }
        let half = self.width / 2;
        for row in y / 2..y1.div_ceil(2).min(self.height / 2) {
            let range = row * half + x / 2..row * half + x1.div_ceil(2).min(half);
            self.u[range.clone()].fill(c.1);
            self.v[range].fill(c.2);
        }
    }

    fn text(&mut self, x: usize, y: usize, scale: usize, text: &str, c: Color) {
        for (i, ch) in text.chars().enumerate() {
            let glyph = font8x8::BASIC_FONTS.get(ch).or_else(|| font8x8::BASIC_FONTS.get('?')).unwrap_or([0; 8]);
            for (row, bits) in glyph.iter().enumerate() {
                for col in (0..8).filter(|col| bits & (1 << col) != 0) {
                    self.fill(x + (i * 8 + col) * scale, y + row * scale, scale, scale, c);
                }
            }
        }
    }
}
