//! Hand-gesture classification, ported from the original web app's
//! `handle()` (VisionXR/index.html) and kept threshold-identical with the
//! C++ (`native/cv-cpp`) and Kotlin (`GestureMath.kt`) implementations:
//!   finger extended  : dist(wrist, tip) > dist(wrist, pip) * 1.12
//!   pinch            : pinch_ratio < 0.33 (starts), > 0.50 (ends)
//!   pointing         : index extended, middle/ring folded, pinch_ratio > 0.42
//!   open palm        : pinch_ratio > 0.60 and all four fingers extended
//!   fist             : every tip closer to the wrist than its pip joint

#[derive(Debug, Clone, Copy)]
pub struct Landmark {
    pub x: f64,
    pub y: f64,
    /// Kept for wire-format parity with MediaPipe (21 × x,y,z). Gesture
    /// classification is 2D on purpose (matches all other layers), so it
    /// is never read here.
    #[allow(dead_code)]
    pub z: f64,
}

pub type Hand = [Landmark; 21];

pub fn hand_from_flat(flat: &[f64]) -> Option<Hand> {
    if flat.len() < 63 {
        return None;
    }
    let mut hand = [Landmark {
        x: 0.0,
        y: 0.0,
        z: 0.0,
    }; 21];
    for i in 0..21 {
        hand[i] = Landmark {
            x: flat[i * 3],
            y: flat[i * 3 + 1],
            z: flat[i * 3 + 2],
        };
    }
    Some(hand)
}

pub fn dist(a: &Landmark, b: &Landmark) -> f64 {
    let dx = a.x - b.x;
    let dy = a.y - b.y;
    (dx * dx + dy * dy).sqrt()
}

/// dist(thumb tip, index tip) / dist(wrist, middle-finger MCP).
pub fn pinch_ratio(hand: &Hand) -> f64 {
    let size = dist(&hand[0], &hand[9]);
    if size <= 1e-9 {
        0.0
    } else {
        dist(&hand[4], &hand[8]) / size
    }
}

pub fn finger_extended(hand: &Hand, tip: usize, pip: usize) -> bool {
    dist(&hand[0], &hand[tip]) > dist(&hand[0], &hand[pip]) * 1.12
}

const FINGERS: [(usize, usize); 4] = [(8, 6), (12, 10), (16, 14), (20, 18)];

pub fn is_fist(hand: &Hand) -> bool {
    FINGERS
        .iter()
        .all(|&(tip, pip)| dist(&hand[0], &hand[tip]) < dist(&hand[0], &hand[pip]))
}

pub fn is_open_palm(hand: &Hand) -> bool {
    pinch_ratio(hand) > 0.60
        && FINGERS
            .iter()
            .all(|&(tip, pip)| finger_extended(hand, tip, pip))
}

pub fn is_pointing(hand: &Hand) -> bool {
    finger_extended(hand, 8, 6)
        && !finger_extended(hand, 12, 10)
        && !finger_extended(hand, 16, 14)
        && pinch_ratio(hand) > 0.42
}

/// Single-label classification. Precedence: fist > open_palm > pointing > pinch.
pub fn classify(hand: &Hand) -> &'static str {
    if is_fist(hand) {
        "fist"
    } else if is_open_palm(hand) {
        "open_palm"
    } else if is_pointing(hand) {
        "pointing"
    } else if pinch_ratio(hand) < 0.33 {
        "pinch"
    } else {
        "none"
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn lm(x: f64, y: f64) -> Landmark {
        Landmark { x, y, z: 0.0 }
    }

    fn base() -> Hand {
        let mut h = [lm(0.0, 0.0); 21];
        h[0] = lm(0.50, 0.90);
        h[9] = lm(0.50, 0.50);
        h
    }

    #[test]
    fn open_palm() {
        let mut h = base();
        h[4] = lm(0.25, 0.55);
        h[6] = lm(0.38, 0.45);
        h[8] = lm(0.35, 0.20);
        h[10] = lm(0.49, 0.42);
        h[12] = lm(0.50, 0.15);
        h[14] = lm(0.60, 0.42);
        h[16] = lm(0.65, 0.20);
        h[18] = lm(0.70, 0.48);
        h[20] = lm(0.80, 0.30);
        assert_eq!(classify(&h), "open_palm");
        assert!(pinch_ratio(&h) > 0.60);
    }

    #[test]
    fn fist() {
        let mut h = base();
        h[4] = lm(0.38, 0.60);
        h[6] = lm(0.38, 0.38);
        h[8] = lm(0.40, 0.45);
        h[10] = lm(0.49, 0.35);
        h[12] = lm(0.48, 0.42);
        h[14] = lm(0.60, 0.35);
        h[16] = lm(0.56, 0.42);
        h[18] = lm(0.70, 0.38);
        h[20] = lm(0.64, 0.45);
        assert_eq!(classify(&h), "fist");
    }

    #[test]
    fn pinch() {
        let mut h = base();
        h[4] = lm(0.36, 0.22);
        h[6] = lm(0.38, 0.45);
        h[8] = lm(0.35, 0.20);
        h[10] = lm(0.49, 0.42);
        h[12] = lm(0.50, 0.40);
        h[14] = lm(0.60, 0.42);
        h[16] = lm(0.65, 0.40);
        h[18] = lm(0.70, 0.48);
        h[20] = lm(0.72, 0.45);
        assert!(pinch_ratio(&h) < 0.33);
        assert_eq!(classify(&h), "pinch");
    }

    #[test]
    fn pointing() {
        let mut h = base();
        h[4] = lm(0.20, 0.60);
        h[6] = lm(0.50, 0.45);
        h[8] = lm(0.50, 0.10);
        h[10] = lm(0.52, 0.48);
        h[12] = lm(0.55, 0.50);
        h[14] = lm(0.60, 0.48);
        h[16] = lm(0.62, 0.52);
        h[18] = lm(0.68, 0.50);
        h[20] = lm(0.70, 0.55);
        assert_eq!(classify(&h), "pointing");
    }

    #[test]
    fn none_case_and_flat_roundtrip() {
        let mut h = base();
        h[4] = lm(0.42, 0.30);
        h[6] = lm(0.40, 0.45);
        h[8] = lm(0.40, 0.45);
        h[10] = lm(0.49, 0.42);
        h[12] = lm(0.49, 0.42);
        h[14] = lm(0.60, 0.42);
        h[16] = lm(0.60, 0.42);
        h[18] = lm(0.70, 0.48);
        h[20] = lm(0.70, 0.48);
        assert_eq!(classify(&h), "none");

        let flat: Vec<f64> = h.iter().flat_map(|p| [p.x, p.y, p.z]).collect();
        let back = hand_from_flat(&flat).expect("63 numbers");
        assert_eq!(classify(&back), "none");
        assert!(hand_from_flat(&flat[..62]).is_none());
    }
}
