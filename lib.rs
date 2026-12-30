use glam::{vec3, Mat4, Vec3};
use jni::objects::{JByteBuffer, JFloatArray, JObject};
use jni::sys::{jboolean, jfloat, jint};
use jni::JNIEnv;
use std::sync::Mutex;

const HALF: f32 = 20.0;
const EYE: f32 = 1.6;
const STRIDE: usize = 6;

struct Enemy { p: Vec3, hp: f32, tank: bool, flash: f32, attack: f32 }

impl Enemy {
    fn radius(&self) -> f32 { if self.tank { 0.9 } else { 0.5 } }
    fn height(&self) -> f32 { if self.tank { 2.4 } else { 1.3 } }
}

#[derive(Default)]
struct Game {
    pos: Vec3, yaw: f32, pitch: f32, hp: f32,
    enemies: Vec<Enemy>,
    wave: u32, score: u32, combo: u32, combo_t: f32,
    runners_left: u32, tanks_left: u32, spawn_t: f32, rest: f32,
    fire_cd: f32, dash_cd: f32, dash_t: f32, dash_dir: Vec3, invuln: f32,
    shake: f32, hit: f32, hurt: f32, time: f32, seed: u32,
}

fn clamp_arena(p: &mut Vec3, r: f32) {
    let l = HALF - r;
    p.x = p.x.clamp(-l, l);
    p.z = p.z.clamp(-l, l);
}

impl Game {
    fn new(seed: u32) -> Self {
        Game { hp: 100.0, rest: 2.0, seed: seed | 1, ..Default::default() }
    }

    fn rand(&mut self) -> f32 {
        self.seed ^= self.seed << 13;
        self.seed ^= self.seed >> 17;
        self.seed ^= self.seed << 5;
        (self.seed % 10000) as f32 / 10000.0
    }

    fn spawn(&mut self, tank: bool) {
        let side = (self.rand() * 4.0) as u32;
        let a = (self.rand() * 2.0 - 1.0) * (HALF - 1.5);
        let e = HALF - 1.5;
        let mut p = match side {
            0 => vec3(a, 0.0, -e),
            1 => vec3(a, 0.0, e),
            2 => vec3(-e, 0.0, a),
            _ => vec3(e, 0.0, a),
        };
        // не спавним рядом с игроком
        if p.distance(self.pos) < 10.0 { p = -p; }
        let hp = if tank { 6.0 + (self.wave / 4) as f32 } else { 1.0 };
        self.enemies.push(Enemy { p, hp, tank, flash: 0.0, attack: 0.0 });
    }

    fn look_dir(&self) -> Vec3 {
        vec3(self.yaw.sin() * self.pitch.cos(), self.pitch.sin(), -self.yaw.cos() * self.pitch.cos())
    }

    fn shoot(&mut self) {
        self.fire_cd = 0.22;
        self.shake = self.shake.max(0.25);
        let origin = self.pos + Vec3::Y * EYE;
        let inv = self.look_dir().recip();
        let mut best: Option<(usize, f32)> = None;
        for (i, e) in self.enemies.iter().enumerate() {
            let r = e.radius();
            let t0 = (e.p + vec3(-r, 0.0, -r) - origin) * inv;
            let t1 = (e.p + vec3(r, e.height(), r) - origin) * inv;
            let near = t0.min(t1).max_element();
            let far = t0.max(t1).min_element();
            if far >= near.max(0.0) && best.map_or(true, |b| near < b.1) {
                best = Some((i, near));
            }
        }
        let Some((i, _)) = best else { return };
        self.hit = 0.15;
        let e = &mut self.enemies[i];
        e.hp -= 1.0;
        e.flash = 0.1;
        if e.hp <= 0.0 {
            let base = if e.tank { 300 } else { 100 };
            self.enemies.swap_remove(i);
            self.combo += 1;
            self.combo_t = 2.5;
            self.score += base * self.combo.min(8);
        }
    }

    fn update(&mut self, dt: f32, mx: f32, my: f32, lx: f32, ly: f32, fire: bool, dash: bool) {
        if self.hp <= 0.0 { return; }
        self.time += dt;
        for t in [&mut self.fire_cd, &mut self.dash_cd, &mut self.dash_t, &mut self.invuln,
                  &mut self.hit, &mut self.hurt, &mut self.combo_t] {
            *t = (*t - dt).max(0.0);
        }
        self.shake = (self.shake - dt * 2.5).max(0.0);
        if self.combo_t == 0.0 { self.combo = 0; }

        self.yaw += lx;
        self.pitch = (self.pitch - ly).clamp(-1.2, 1.2);
        let fwd = vec3(self.yaw.sin(), 0.0, -self.yaw.cos());
        let right = vec3(self.yaw.cos(), 0.0, self.yaw.sin());
        let wish = (fwd * my + right * mx).clamp_length_max(1.0);
        if dash && self.dash_cd == 0.0 {
            self.dash_dir = if wish.length() > 0.1 { wish.normalize() } else { fwd };
            self.dash_t = 0.18;
            self.dash_cd = 2.5;
            self.invuln = 0.35;
        }
        let vel = if self.dash_t > 0.0 { self.dash_dir * 24.0 } else { wish * 6.0 };
        self.pos += vel * dt;
        clamp_arena(&mut self.pos, 0.5);
        if fire && self.fire_cd == 0.0 { self.shoot(); }

        // волны
        if self.rest > 0.0 {
            self.rest = (self.rest - dt).max(0.0);
            if self.rest == 0.0 {
                self.wave += 1;
                self.runners_left = 2 + self.wave * 2;
                self.tanks_left = self.wave / 2;
            }
        } else if self.runners_left + self.tanks_left > 0 {
            self.spawn_t -= dt;
            if self.spawn_t <= 0.0 && self.enemies.len() < 30 {
                self.spawn_t = (0.9 - self.wave as f32 * 0.04).max(0.25);
                let total = (self.runners_left + self.tanks_left) as f32;
                if self.rand() * total < self.tanks_left as f32 {
                    self.tanks_left -= 1;
                    self.spawn(true);
                } else {
                    self.runners_left -= 1;
                    self.spawn(false);
                }
            }
        } else if self.enemies.is_empty() {
            self.rest = 4.0;
            self.hp = (self.hp + 30.0).min(100.0);
        }

        // враги
        let target = self.pos;
        let wave = self.wave as f32;
        let safe = self.invuln > 0.0;
        let mut damage = 0.0;
        self.enemies.retain_mut(|e| {
            e.flash = (e.flash - dt).max(0.0);
            e.attack = (e.attack - dt).max(0.0);
            let speed = if e.tank { (1.6 + wave * 0.12).min(3.2) } else { (3.6 + wave * 0.3).min(7.5) };
            let to = target - e.p;
            let dist = to.length();
            let reach = e.radius() + 0.5;
            if dist > reach * 0.9 { e.p += to / dist * speed * dt; }
            if dist < reach && !safe {
                if !e.tank {
                    damage += 12.0;
                    return false; // бегун взрывается при таране
                }
                if e.attack == 0.0 {
                    damage += 22.0;
                    e.attack = 1.0;
                }
            }
            true
        });
        for i in 0..self.enemies.len() {
            for j in (i + 1)..self.enemies.len() {
                let d = self.enemies[j].p - self.enemies[i].p;
                let len = d.length();
                let min = self.enemies[i].radius() + self.enemies[j].radius();
                if len < min && len > 0.001 {
                    let push = d / len * (min - len) * 0.5;
                    self.enemies[i].p -= push;
                    self.enemies[j].p += push;
                }
            }
            let r = self.enemies[i].radius();
            clamp_arena(&mut self.enemies[i].p, r);
        }
        if damage > 0.0 {
            self.hp = (self.hp - damage).max(0.0);
            self.hurt = 0.35;
            self.shake = 0.8;
            self.combo = 0;
        }
    }

    fn view_proj(&self, aspect: f32) -> Mat4 {
        let s = self.shake * 0.08;
        let jitter = vec3((self.time * 67.0).sin() * s, (self.time * 89.0).cos() * s, 0.0);
        let eye = self.pos + Vec3::Y * EYE + jitter;
        Mat4::perspective_rh_gl(70f32.to_radians(), aspect, 0.1, 100.0)
            * Mat4::from_rotation_z(jitter.x * 0.15)
            * Mat4::from_rotation_x(-self.pitch)
            * Mat4::from_rotation_y(self.yaw)
            * Mat4::from_translation(-eye)
    }

    fn mesh(&self, out: &mut Vec<f32>) {
        for x in 0..10 {
            for z in 0..10 {
                let c = if (x + z) % 2 == 0 { vec3(0.36, 0.40, 0.46) } else { vec3(0.29, 0.32, 0.38) };
                let (a, b) = (x as f32 * 4.0 - HALF, z as f32 * 4.0 - HALF);
                quad(out, [vec3(a, 0.0, b), vec3(a + 4.0, 0.0, b), vec3(a + 4.0, 0.0, b + 4.0), vec3(a, 0.0, b + 4.0)], c);
            }
        }
        let wall = vec3(0.35, 0.55, 0.70);
        for s in [-1.0f32, 1.0] {
            cuboid(out, vec3(s * (HALF + 0.5), 1.5, 0.0), vec3(0.5, 1.5, HALF + 1.0), wall);
            cuboid(out, vec3(0.0, 1.5, s * (HALF + 0.5)), vec3(HALF, 1.5, 0.5), wall * 0.85);
        }
        for e in &self.enemies {
            let flash = e.flash > 0.0;
            if e.tank {
                let c = if flash { Vec3::ONE } else { vec3(0.18, 0.12, 0.22) };
                cuboid(out, e.p + Vec3::Y * 1.0, vec3(0.9, 1.0, 0.9), c);
                cuboid(out, e.p + Vec3::Y * 2.2, vec3(0.45, 0.2, 0.45), vec3(0.8, 0.3, 0.9));
            } else {
                let c = if flash { Vec3::ONE } else { vec3(0.95, 0.15, 0.12) };
                let top = e.p + Vec3::Y * 1.3;
                let b = [vec3(-0.5, 0.1, -0.5), vec3(0.5, 0.1, -0.5), vec3(0.5, 0.1, 0.5), vec3(-0.5, 0.1, 0.5)]
                    .map(|v| v + e.p);
                for i in 0..4 {
                    let shade = [1.0, 0.8, 0.65, 0.5][i];
                    for v in [b[i], b[(i + 1) % 4], top] { vertex(out, v, c * shade); }
                }
                quad(out, b, c * 0.4);
            }
        }
    }
}

fn vertex(out: &mut Vec<f32>, p: Vec3, c: Vec3) {
    out.extend_from_slice(&[p.x, p.y, p.z, c.x, c.y, c.z]);
}

fn quad(out: &mut Vec<f32>, q: [Vec3; 4], c: Vec3) {
    for i in [0, 1, 2, 0, 2, 3] { vertex(out, q[i], c); }
}

fn cuboid(out: &mut Vec<f32>, m: Vec3, h: Vec3, c: Vec3) {
    let p = |x: f32, y: f32, z: f32| m + h * vec3(x, y, z);
    let v = [p(-1., -1., -1.), p(1., -1., -1.), p(1., 1., -1.), p(-1., 1., -1.),
             p(-1., -1., 1.), p(1., -1., 1.), p(1., 1., 1.), p(-1., 1., 1.)];
    let faces = [([3, 2, 6, 7], 1.0), ([4, 5, 6, 7], 0.85), ([0, 1, 2, 3], 0.7),
                 ([1, 5, 6, 2], 0.6), ([0, 4, 7, 3], 0.75), ([0, 1, 5, 4], 0.45)];
    for (f, shade) in faces {
        quad(out, f.map(|i| v[i]), c * shade);
    }
}

static GAME: Mutex<Option<Game>> = Mutex::new(None);

#[no_mangle]
pub extern "system" fn Java_com_example_game_MainActivity_nativeReset(_env: JNIEnv, _this: JObject, seed: jint) {
    if let Ok(mut g) = GAME.lock() {
        *g = Some(Game::new(seed as u32));
    }
}

#[no_mangle]
pub extern "system" fn Java_com_example_game_MainActivity_nativeFrame(
    env: JNIEnv, _this: JObject,
    dt: jfloat, mx: jfloat, my: jfloat, lx: jfloat, ly: jfloat,
    fire: jboolean, dash: jboolean, aspect: jfloat,
    buffer: JByteBuffer, matrix: JFloatArray, hud: JFloatArray,
) -> jint {
    let Ok(mut guard) = GAME.lock() else { return 0 };
    let g = guard.get_or_insert_with(|| Game::new(1));
    g.update(dt.clamp(0.0, 0.05), mx, my, lx, ly, fire != 0, dash != 0);

    let data = [
        g.hp, g.wave as f32, g.score as f32, g.combo as f32,
        1.0 - g.dash_cd / 2.5, g.hit, g.hurt, g.rest,
    ];
    let _ = env.set_float_array_region(&hud, 0, &data);
    let _ = env.set_float_array_region(&matrix, 0, &g.view_proj(aspect).to_cols_array());

    let mut verts = Vec::with_capacity(16384);
    g.mesh(&mut verts);
    let (Ok(ptr), Ok(cap)) = (env.get_direct_buffer_address(&buffer), env.get_direct_buffer_capacity(&buffer))
    else { return 0 };
    let n = verts.len().min(cap / 4);
    // SAFETY: прямой буфер Java, n * 4 байт не выходит за его ёмкость
    unsafe { std::ptr::copy_nonoverlapping(verts.as_ptr() as *const u8, ptr, n * 4) };
    (n / STRIDE) as jint
}
