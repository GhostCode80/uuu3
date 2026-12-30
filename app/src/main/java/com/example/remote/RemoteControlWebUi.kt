package com.example.remote

/**
 * Self-contained Liquid Glass (3D glassmorphism) responsive web dashboard served by
 * [RemoteControlServer] for PC Remote Control.
 *
 * Visual system:
 * - Deep midnight navy (#090D1E) base with abstract 3D fluid wave SVG layers and blurred
 *   radial glows in cobalt blue (#2563EB), royal indigo (#4F46E5), and soft violet (#7C3AED).
 * - Frosted glass containers with linear gradient fills (rgba(255,255,255,0.15) to 0.04),
 *   24px backdrop-filter blur, 24px border-radius, 1px specular borders, and inset top sheen.
 * - Zero external CDN calls; strict CSP compatible; XSS-safe DOM creation via textContent.
 *
 * Connects to the real phone backend when available and falls back to clearly-labeled
 * Simulated Preview Mode (with live speed fluctuations and watchdog auto-restart demo)
 * when opened offline or toggled via the Preview pill.
 */
object RemoteControlWebUi {
    val HTML: String = """
<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Water Drive Live — Cloud &amp; Torrent Console</title>
<style>
:root{
  --bg:#090D1E;
  --cobalt:#2563EB;
  --indigo:#4F46E5;
  --violet:#7C3AED;
  --cyan:#38BDF8;
  --emerald:#34D399;
  --amber:#FBBF24;
  --rose:#FB7185;
  --text:#FFFFFF;
  --muted:rgba(255,255,255,0.65);
  --muted-soft:rgba(255,255,255,0.45);
  --glass-bg:linear-gradient(145deg, rgba(255,255,255,0.15) 0%, rgba(255,255,255,0.04) 100%);
  --glass-bg-hover:linear-gradient(145deg, rgba(255,255,255,0.19) 0%, rgba(255,255,255,0.065) 100%);
  --glass-border:rgba(255,255,255,0.25);
  --glass-border-strong:rgba(255,255,255,0.38);
  --glass-shadow:0 22px 54px rgba(3,6,18,0.58), inset 0 1px 0 rgba(255,255,255,0.34), inset 0 -1px 0 rgba(255,255,255,0.05);
  --radius-card:24px;
  --radius-row:20px;
  --pill:9999px;
}
*{box-sizing:border-box}
html,body{margin:0;padding:0;min-height:100vh;background:var(--bg);color:var(--text)}
body{
  font-family:'Inter','SF Pro Display',-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,system-ui,sans-serif;
  font-size:14px;
  line-height:1.45;
  overflow-x:hidden;
  -webkit-font-smoothing:antialiased;
}

/* Layered 3D Fluid Wave & Radial Glow Backdrop */
.backdrop{
  position:fixed;inset:0;z-index:0;overflow:hidden;pointer-events:none;
  background:radial-gradient(ellipse at 18% 12%, rgba(37,99,235,0.28) 0%, transparent 52%),
             radial-gradient(ellipse at 85% 22%, rgba(124,58,237,0.30) 0%, transparent 50%),
             radial-gradient(ellipse at 52% 92%, rgba(79,70,229,0.28) 0%, transparent 56%),
             var(--bg);
}
.orb{
  position:absolute;border-radius:50%;filter:blur(72px);opacity:0.55;
  animation:floatOrb 16s ease-in-out infinite alternate;
}
.orb.o1{width:520px;height:520px;top:-140px;left:-100px;background:radial-gradient(circle,#2563EB,transparent 68%)}
.orb.o2{width:560px;height:560px;top:60px;right:-160px;background:radial-gradient(circle,#7C3AED,transparent 68%);animation-delay:-5s;animation-duration:19s}
.orb.o3{width:620px;height:620px;bottom:-220px;left:22%;background:radial-gradient(circle,#4F46E5,transparent 70%);animation-delay:-10s;animation-duration:22s}
.wave-layer{
  position:absolute;inset:0;width:100%;height:100%;opacity:0.65;filter:blur(2px);
}
@keyframes floatOrb{
  0%{transform:translate3d(0,0,0) scale(1)}
  100%{transform:translate3d(38px,28px,0) scale(1.08)}
}

/* Main Container */
.shell{
  position:relative;z-index:1;max-width:1160px;margin:0 auto;padding:22px 18px 64px;
  display:flex;flex-direction:column;gap:20px;
}

/* Reusable Frosted Liquid Glass Surface */
.glass{
  position:relative;
  background:var(--glass-bg);
  backdrop-filter:blur(24px);
  -webkit-backdrop-filter:blur(24px);
  border:1px solid var(--glass-border);
  border-radius:var(--radius-card);
  box-shadow:var(--glass-shadow);
  transition:transform .25s ease, border-color .25s ease, background .25s ease, box-shadow .25s ease;
}
.glass::before{
  content:"";position:absolute;inset:0;border-radius:inherit;pointer-events:none;
  background:linear-gradient(180deg, rgba(255,255,255,0.14) 0%, rgba(255,255,255,0.0) 36%);
}

/* 1. Top Navigation Bar */
.topbar{
  display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:14px;
  padding:12px 18px;border-radius:var(--pill);
}
@media(max-width:640px){.topbar{border-radius:24px;padding:14px 16px}}
.brand{display:flex;align-items:center;gap:12px;min-width:0}
.brand-badge{
  width:40px;height:40px;border-radius:50%;flex-shrink:0;
  display:grid;place-items:center;
  background:linear-gradient(135deg, rgba(56,189,248,0.45), rgba(124,58,237,0.55));
  border:1px solid rgba(255,255,255,0.38);
  box-shadow:0 6px 20px rgba(79,70,229,0.55), inset 0 1px 0 rgba(255,255,255,0.55);
}
.brand-text{display:flex;flex-direction:column;min-width:0}
.brand-title{font-size:17px;font-weight:700;letter-spacing:-0.02em;color:#fff;white-space:nowrap}
.brand-sub{font-size:11px;color:var(--muted);white-space:nowrap;overflow:hidden;text-overflow:ellipsis}

.nav-right{display:flex;flex-wrap:wrap;align-items:center;gap:8px}
.status-pill{
  display:inline-flex;align-items:center;gap:8px;
  padding:7px 14px;border-radius:var(--pill);
  background:rgba(9,13,30,0.45);
  border:1px solid rgba(255,255,255,0.20);
  box-shadow:inset 0 1px 0 rgba(255,255,255,0.18);
  font-size:12px;font-weight:600;color:#fff;white-space:nowrap;
}
.pulse-dot{
  width:8px;height:8px;border-radius:50%;background:var(--amber);
  box-shadow:0 0 12px var(--amber);animation:pulseDot 2s ease-in-out infinite;
}
.pulse-dot.live{background:var(--emerald);box-shadow:0 0 12px var(--emerald)}
.pulse-dot.sim{background:var(--cyan);box-shadow:0 0 12px var(--cyan)}
@keyframes pulseDot{
  0%,100%{transform:scale(1);opacity:1}
  50%{transform:scale(1.32);opacity:0.65}
}

/* Pill Buttons */
button{
  font-family:inherit;font-size:12px;font-weight:600;color:#fff;cursor:pointer;
  border-radius:var(--pill);border:1px solid rgba(255,255,255,0.22);
  background:linear-gradient(145deg, rgba(255,255,255,0.16), rgba(255,255,255,0.05));
  box-shadow:inset 0 1px 0 rgba(255,255,255,0.28), 0 4px 14px rgba(0,0,0,0.22);
  padding:8px 15px;display:inline-flex;align-items:center;gap:7px;
  transition:transform .18s ease, border-color .18s ease, background .18s ease, box-shadow .18s ease, opacity .18s ease;
  white-space:nowrap;
}
button:hover:not(:disabled){
  transform:translateY(-1px);
  border-color:rgba(255,255,255,0.42);
  background:linear-gradient(145deg, rgba(255,255,255,0.24), rgba(255,255,255,0.08));
}
button:active:not(:disabled){transform:translateY(0) scale(0.98)}
button:disabled{opacity:0.45;cursor:not-allowed}
button.primary{
  background:linear-gradient(135deg, #2563EB 0%, #4F46E5 55%, #7C3AED 100%);
  border-color:rgba(255,255,255,0.38);
  box-shadow:0 8px 24px rgba(79,70,229,0.50), inset 0 1px 0 rgba(255,255,255,0.42);
}
button.primary:hover:not(:disabled){
  box-shadow:0 10px 30px rgba(124,58,237,0.62), inset 0 1px 0 rgba(255,255,255,0.52);
}
button.emerald{
  background:linear-gradient(135deg, rgba(52,211,153,0.34), rgba(16,185,129,0.18));
  border-color:rgba(52,211,153,0.52);color:#ECFDF5;
}
button.amber{
  background:linear-gradient(135deg, rgba(251,191,36,0.30), rgba(245,158,11,0.14));
  border-color:rgba(251,191,36,0.48);color:#FEF3C7;
}
button.danger{
  background:linear-gradient(135deg, rgba(251,113,133,0.26), rgba(225,29,72,0.12));
  border-color:rgba(251,113,133,0.45);color:#FFE4E6;
}
button.ghost{background:rgba(255,255,255,0.06);border-color:rgba(255,255,255,0.16)}
button.sm{padding:6px 12px;font-size:11px;gap:5px}
button.icon-only{padding:8px;width:36px;height:36px;justify-content:center}

/* 2. Hero Glass Summary Card */
.hero{padding:24px;display:flex;flex-direction:column;gap:18px}
.hero-head{display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:10px}
.eyebrow{
  font-size:11px;font-weight:700;letter-spacing:0.12em;text-transform:uppercase;
  color:var(--muted);
}
.hero-chips{display:flex;flex-wrap:wrap;gap:8px}
.chip{
  display:inline-flex;align-items:center;gap:6px;
  padding:5px 12px;border-radius:var(--pill);
  background:rgba(255,255,255,0.08);
  border:1px solid rgba(255,255,255,0.18);
  font-size:11px;font-weight:600;color:rgba(255,255,255,0.88);
  white-space:nowrap;
}
.metrics-grid{
  display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:16px;
}
@media(max-width:780px){.metrics-grid{grid-template-columns:1fr}}
.metric-box{
  position:relative;overflow:hidden;
  padding:18px;border-radius:20px;
  background:linear-gradient(155deg, rgba(255,255,255,0.12) 0%, rgba(255,255,255,0.03) 100%);
  border:1px solid rgba(255,255,255,0.18);
  box-shadow:inset 0 1px 0 rgba(255,255,255,0.24);
  display:flex;flex-direction:column;gap:10px;
  transition:transform .22s ease, border-color .22s ease;
}
.metric-box:hover{transform:translateY(-2px);border-color:rgba(255,255,255,0.34)}
.metric-top{display:flex;align-items:center;justify-content:space-between;gap:10px}
.metric-label{font-size:12px;font-weight:500;color:var(--muted)}
.glow-icon{
  width:38px;height:38px;border-radius:50%;flex-shrink:0;
  display:grid;place-items:center;
  border:1px solid rgba(255,255,255,0.28);
  box-shadow:inset 0 1px 0 rgba(255,255,255,0.45);
}
.glow-icon.cyan{background:radial-gradient(circle at 30% 30%, rgba(56,189,248,0.45), rgba(37,99,235,0.20));box-shadow:0 6px 20px rgba(56,189,248,0.32), inset 0 1px 0 rgba(255,255,255,0.45)}
.glow-icon.violet{background:radial-gradient(circle at 30% 30%, rgba(167,139,250,0.48), rgba(124,58,237,0.22));box-shadow:0 6px 20px rgba(124,58,237,0.36), inset 0 1px 0 rgba(255,255,255,0.45)}
.glow-icon.emerald{background:radial-gradient(circle at 30% 30%, rgba(52,211,153,0.45), rgba(16,185,129,0.20));box-shadow:0 6px 20px rgba(52,211,153,0.30), inset 0 1px 0 rgba(255,255,255,0.45)}
.glow-icon.amber{background:radial-gradient(circle at 30% 30%, rgba(251,191,36,0.45), rgba(217,119,6,0.20));box-shadow:0 6px 20px rgba(251,191,36,0.30), inset 0 1px 0 rgba(255,255,255,0.45)}
.glow-icon.rose{background:radial-gradient(circle at 30% 30%, rgba(251,113,133,0.45), rgba(225,29,72,0.20));box-shadow:0 6px 20px rgba(251,113,133,0.30), inset 0 1px 0 rgba(255,255,255,0.45)}

.metric-value{
  font-size:30px;font-weight:700;letter-spacing:-0.03em;color:#fff;
  font-variant-numeric:tabular-nums;line-height:1.1;
}
.metric-foot{display:flex;align-items:center;justify-content:space-between;gap:8px;font-size:11px;color:var(--muted)}
.spark{width:100%;height:44px;display:block;overflow:visible}

/* 3. Smart Speed Watchdog Panel */
.watchdog{padding:22px 24px;display:flex;flex-direction:column;gap:18px}
.watchdog-top{display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:14px}
.watchdog-title-group{display:flex;align-items:center;gap:14px;min-width:0}
.watchdog-title-group h2{margin:0;font-size:17px;font-weight:700;letter-spacing:-0.015em;color:#fff}
.watchdog-title-group p{margin:2px 0 0;font-size:12px;color:var(--muted)}

/* Glass Toggle Switch */
.toggle-wrap{display:inline-flex;align-items:center;gap:10px;cursor:pointer;user-select:none}
.toggle-state{font-size:12px;font-weight:700;letter-spacing:0.04em;color:var(--muted)}
.toggle-state.on{color:var(--emerald)}
.switch{position:relative;display:inline-block;width:54px;height:30px;flex-shrink:0}
.switch input{opacity:0;width:0;height:0}
.switch-track{
  position:absolute;inset:0;border-radius:var(--pill);
  background:rgba(255,255,255,0.10);
  border:1px solid rgba(255,255,255,0.24);
  box-shadow:inset 0 2px 6px rgba(0,0,0,0.35);
  transition:all .24s ease;
}
.switch-thumb{
  position:absolute;top:3px;left:3px;width:22px;height:22px;border-radius:50%;
  background:linear-gradient(145deg,#FFFFFF,#DBEAFE);
  box-shadow:0 3px 10px rgba(0,0,0,0.40), inset 0 1px 0 #fff;
  transition:transform .24s cubic-bezier(.34,1.56,.64,1);
}
.switch input:checked + .switch-track{
  background:linear-gradient(135deg,#2563EB,#7C3AED);
  border-color:rgba(255,255,255,0.42);
  box-shadow:0 0 18px rgba(79,70,229,0.58), inset 0 1px 0 rgba(255,255,255,0.35);
}
.switch input:checked + .switch-track .switch-thumb{transform:translateX(24px)}

.watchdog-controls{
  display:grid;grid-template-columns:1.35fr 1fr;gap:18px;align-items:stretch;
}
@media(max-width:780px){.watchdog-controls{grid-template-columns:1fr}}
.control-card{
  padding:16px 18px;border-radius:20px;
  background:rgba(9,13,30,0.34);
  border:1px solid rgba(255,255,255,0.14);
  box-shadow:inset 0 1px 0 rgba(255,255,255,0.14);
  display:flex;flex-direction:column;gap:12px;
}
.control-row{display:flex;align-items:center;justify-content:space-between;gap:10px}
.control-label{font-size:12px;font-weight:600;color:var(--muted)}
.threshold-pill{
  padding:4px 12px;border-radius:var(--pill);
  background:linear-gradient(135deg, rgba(56,189,248,0.28), rgba(124,58,237,0.28));
  border:1px solid rgba(255,255,255,0.30);
  font-size:13px;font-weight:700;color:#fff;font-variant-numeric:tabular-nums;
}

/* Smooth Capsule Range Slider */
.capsule-slider{
  -webkit-appearance:none;appearance:none;width:100%;height:12px;border-radius:var(--pill);
  background:linear-gradient(90deg, #38BDF8 0%, #4F46E5 var(--pct,37.5%), rgba(255,255,255,0.12) var(--pct,37.5%));
  border:1px solid rgba(255,255,255,0.22);
  box-shadow:inset 0 1px 4px rgba(0,0,0,0.4);
  outline:none;cursor:pointer;
}
.capsule-slider::-webkit-slider-thumb{
  -webkit-appearance:none;appearance:none;width:24px;height:24px;border-radius:50%;
  background:linear-gradient(145deg,#FFFFFF,#E0E7FF);
  border:2px solid #4F46E5;
  box-shadow:0 0 0 4px rgba(124,58,237,0.28), 0 6px 16px rgba(0,0,0,0.45);
  cursor:grab;transition:transform .16s ease, box-shadow .16s ease;
}
.capsule-slider::-webkit-slider-thumb:hover{transform:scale(1.12);box-shadow:0 0 0 6px rgba(56,189,248,0.34), 0 6px 18px rgba(0,0,0,0.5)}
.capsule-slider::-moz-range-thumb{
  width:24px;height:24px;border-radius:50%;
  background:linear-gradient(145deg,#FFFFFF,#E0E7FF);
  border:2px solid #4F46E5;
  box-shadow:0 0 0 4px rgba(124,58,237,0.28), 0 6px 16px rgba(0,0,0,0.45);
  cursor:grab;
}
.slider-scale{display:flex;justify-content:space-between;font-size:10px;color:var(--muted-soft);font-variant-numeric:tabular-nums}

.cooldown-pills{display:flex;flex-wrap:wrap;gap:8px}
.cooldown-pill{
  padding:7px 14px;border-radius:var(--pill);font-size:12px;font-weight:600;
  background:rgba(255,255,255,0.06);border:1px solid rgba(255,255,255,0.18);
  color:var(--muted);box-shadow:none;
}
.cooldown-pill.active{
  background:linear-gradient(135deg, rgba(37,99,235,0.65), rgba(124,58,237,0.65));
  border-color:rgba(255,255,255,0.42);color:#fff;
  box-shadow:0 4px 16px rgba(79,70,229,0.45), inset 0 1px 0 rgba(255,255,255,0.35);
}

.watchdog-live{
  display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:10px;
  padding:11px 16px;border-radius:var(--pill);
  background:rgba(52,211,153,0.10);
  border:1px solid rgba(52,211,153,0.30);
  font-size:12px;font-weight:600;color:#D1FAE5;
  transition:all .25s ease;
}
@media(max-width:640px){.watchdog-live{border-radius:16px}}
.watchdog-live.restarting{
  background:rgba(251,191,36,0.14);
  border-color:rgba(251,191,36,0.45);
  color:#FEF3C7;
  box-shadow:0 0 24px rgba(251,191,36,0.20);
}
.watchdog-live.off{
  background:rgba(255,255,255,0.05);
  border-color:rgba(255,255,255,0.16);
  color:var(--muted);
}
.watchdog-live-left{display:flex;align-items:center;gap:9px;min-width:0}
.watchdog-live-text{white-space:nowrap;overflow:hidden;text-overflow:ellipsis}

/* 4. Active Downloads & Transfers Lists */
.section-head{
  display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:10px;
  padding:0 4px;
}
.section-head h2{margin:0;font-size:17px;font-weight:700;letter-spacing:-0.015em;color:#fff}
.section-meta{display:flex;align-items:center;gap:8px;flex-wrap:wrap}

.rows{display:flex;flex-direction:column;gap:12px}
.dl-row{
  padding:16px 18px;border-radius:var(--radius-row);
  background:var(--glass-bg);
  backdrop-filter:blur(24px);-webkit-backdrop-filter:blur(24px);
  border:1px solid var(--glass-border);
  box-shadow:0 14px 36px rgba(3,6,18,0.45), inset 0 1px 0 rgba(255,255,255,0.28);
  display:flex;flex-direction:column;gap:12px;
  transition:transform .22s ease, border-color .22s ease, background .22s ease, box-shadow .22s ease;
}
.dl-row:hover{
  transform:translateY(-2px);
  background:var(--glass-bg-hover);
  border-color:var(--glass-border-strong);
  box-shadow:0 20px 44px rgba(3,6,18,0.58), inset 0 1px 0 rgba(255,255,255,0.38);
}
.dl-row.stalled{border-color:rgba(251,191,36,0.52);box-shadow:0 14px 36px rgba(251,191,36,0.14), inset 0 1px 0 rgba(251,191,36,0.35)}
.dl-main{display:flex;align-items:center;gap:14px}
.dl-info{flex:1;min-width:0;display:flex;flex-direction:column;gap:3px}
.dl-title-line{display:flex;align-items:center;gap:8px;flex-wrap:wrap}
.dl-name{font-size:14px;font-weight:650;color:#fff;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;max-width:100%}
.dl-sub{font-size:12px;color:var(--muted);white-space:nowrap;overflow:hidden;text-overflow:ellipsis}

.badge{
  display:inline-flex;align-items:center;gap:5px;
  padding:3px 10px;border-radius:var(--pill);
  font-size:10px;font-weight:700;letter-spacing:0.05em;text-transform:uppercase;
  border:1px solid transparent;white-space:nowrap;
}
.b-dl{background:rgba(56,189,248,0.18);color:#7DD3FC;border-color:rgba(56,189,248,0.40)}
.b-up{background:rgba(167,139,250,0.22);color:#DDD6FE;border-color:rgba(167,139,250,0.44)}
.b-done{background:rgba(52,211,153,0.18);color:#6EE7B7;border-color:rgba(52,211,153,0.44)}
.b-warn{background:rgba(251,191,36,0.20);color:#FDE68A;border-color:rgba(251,191,36,0.48)}
.b-err{background:rgba(251,113,133,0.20);color:#FECDD3;border-color:rgba(251,113,133,0.45)}
.b-paused{background:rgba(255,255,255,0.10);color:rgba(255,255,255,0.75);border-color:rgba(255,255,255,0.22)}

.dl-speed{
  text-align:right;flex-shrink:0;display:flex;flex-direction:column;align-items:flex-end;gap:2px;
  font-variant-numeric:tabular-nums;
}
.dl-speed-main{font-size:15px;font-weight:700;color:#fff;white-space:nowrap}
.dl-speed-sub{font-size:11px;color:var(--muted);white-space:nowrap}

.progress-track{
  position:relative;height:9px;border-radius:var(--pill);overflow:hidden;
  background:rgba(9,13,30,0.55);
  border:1px solid rgba(255,255,255,0.14);
  box-shadow:inset 0 1px 4px rgba(0,0,0,0.45);
}
.progress-fill{
  position:relative;height:100%;border-radius:var(--pill);
  background:linear-gradient(90deg, #2563EB 0%, #38BDF8 55%, #7C3AED 100%);
  box-shadow:0 0 16px rgba(56,189,248,0.55);
  transition:width .45s cubic-bezier(.22,1,.36,1);
}
.progress-fill.active::after{
  content:"";position:absolute;inset:0;
  background:linear-gradient(90deg, transparent 0%, rgba(255,255,255,0.38) 50%, transparent 100%);
  animation:shimmer 2.2s linear infinite;
}
.progress-fill.up{background:linear-gradient(90deg,#4F46E5,#A855F7,#F472B6);box-shadow:0 0 16px rgba(168,85,247,0.55)}
.progress-fill.done{background:linear-gradient(90deg,#10B981,#34D399,#38BDF8);box-shadow:0 0 14px rgba(52,211,153,0.45)}
.progress-fill.warn{background:linear-gradient(90deg,#F59E0B,#FBBF24);box-shadow:0 0 14px rgba(251,191,36,0.50)}
.progress-fill.err{background:linear-gradient(90deg,#E11D48,#FB7185);box-shadow:0 0 14px rgba(251,113,133,0.45)}
@keyframes shimmer{0%{transform:translateX(-100%)}100%{transform:translateX(100%)}}

.dl-foot{display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:10px}
.dl-stats{font-size:12px;color:var(--muted);font-variant-numeric:tabular-nums}
.dl-actions{display:flex;flex-wrap:wrap;gap:6px}
.empty{
  padding:32px 18px;text-align:center;color:var(--muted);font-size:13px;
  border-radius:var(--radius-row);border:1px dashed rgba(255,255,255,0.22);
  background:rgba(255,255,255,0.03);
}
.err-text{color:#FDA4AF;font-size:12px}

/* Modal Overlays (Quick-Add & Login) */
.overlay{
  position:fixed;inset:0;z-index:100;display:none;align-items:center;justify-content:center;padding:18px;
  background:rgba(5,8,20,0.72);backdrop-filter:blur(12px);-webkit-backdrop-filter:blur(12px);
}
.overlay.show{display:flex}
.modal{width:100%;max-width:540px;padding:24px;display:flex;flex-direction:column;gap:16px}
.modal-head{display:flex;align-items:center;justify-content:space-between;gap:10px}
.modal-head h3{margin:0;font-size:18px;font-weight:700;color:#fff}
.field{display:flex;flex-direction:column;gap:6px}
.field label{font-size:12px;font-weight:500;color:var(--muted)}
input[type=text],input[type=password],select,textarea{
  width:100%;padding:11px 14px;border-radius:16px;
  background:rgba(9,13,30,0.55);color:#fff;font-family:inherit;font-size:13px;
  border:1px solid rgba(255,255,255,0.20);outline:none;
  box-shadow:inset 0 1px 4px rgba(0,0,0,0.35);
  transition:border-color .18s ease, box-shadow .18s ease;
}
input:focus,select:focus,textarea:focus{
  border-color:var(--cyan);
  box-shadow:0 0 0 3px rgba(56,189,248,0.20), inset 0 1px 4px rgba(0,0,0,0.35);
}
textarea{min-height:76px;resize:vertical}
.grid2{display:grid;grid-template-columns:1fr 1fr;gap:12px}
@media(max-width:560px){.grid2{grid-template-columns:1fr}}
.dropzone{
  display:flex;align-items:center;justify-content:space-between;gap:10px;
  padding:11px 14px;border-radius:16px;border:1px dashed rgba(255,255,255,0.28);
  background:rgba(9,13,30,0.36);color:var(--muted);font-size:12px;
}
.dropzone.drag{border-color:var(--cyan);background:rgba(56,189,248,0.14);color:#fff}
.modal-actions{display:flex;flex-wrap:wrap;align-items:center;justify-content:flex-end;gap:8px;margin-top:4px}

.toast{
  position:fixed;right:20px;bottom:20px;z-index:120;max-width:360px;
  padding:12px 18px;border-radius:var(--pill);
  background:linear-gradient(145deg, rgba(24,33,64,0.92), rgba(15,23,48,0.88));
  backdrop-filter:blur(20px);-webkit-backdrop-filter:blur(20px);
  border:1px solid rgba(56,189,248,0.50);
  box-shadow:0 16px 40px rgba(0,0,0,0.55), inset 0 1px 0 rgba(255,255,255,0.25);
  color:#fff;font-size:13px;font-weight:500;display:none;
}
.toast.err{border-color:rgba(251,113,133,0.62)}
.hidden{display:none!important}
</style>
</head>
<body>

<!-- Abstract 3D Fluid Wave & Radial Glow Background -->
<div class="backdrop" aria-hidden="true">
  <div class="orb o1"></div>
  <div class="orb o2"></div>
  <div class="orb o3"></div>
  <svg class="wave-layer" viewBox="0 0 1440 900" preserveAspectRatio="xMidYMid slice">
    <defs>
      <linearGradient id="waveA" x1="0%" y1="0%" x2="100%" y2="100%">
        <stop offset="0%" stop-color="#2563EB" stop-opacity="0.42"/>
        <stop offset="50%" stop-color="#4F46E5" stop-opacity="0.32"/>
        <stop offset="100%" stop-color="#7C3AED" stop-opacity="0.16"/>
      </linearGradient>
      <linearGradient id="waveB" x1="100%" y1="0%" x2="0%" y2="100%">
        <stop offset="0%" stop-color="#7C3AED" stop-opacity="0.40"/>
        <stop offset="52%" stop-color="#4F46E5" stop-opacity="0.24"/>
        <stop offset="100%" stop-color="#2563EB" stop-opacity="0.06"/>
      </linearGradient>
    </defs>
    <path d="M-80,320 C180,140 420,460 720,280 C1020,100 1240,340 1520,200 L1520,560 C1220,420 960,620 680,460 C400,300 160,560 -80,460 Z" fill="url(#waveA)"/>
    <path d="M-80,620 C220,460 480,760 800,560 C1120,360 1260,640 1520,510 L1520,940 L-80,940 Z" fill="url(#waveB)"/>
    <path d="M-60,120 C260,260 540,-40 880,140 C1140,275 1300,80 1500,150" fill="none" stroke="rgba(255,255,255,0.14)" stroke-width="1.5"/>
    <path d="M-60,680 C280,520 580,820 920,620 C1180,470 1320,700 1520,590" fill="none" stroke="rgba(255,255,255,0.10)" stroke-width="1.5"/>
  </svg>
</div>

<!-- PIN Unlock Overlay (Real Phone Server Mode) -->
<div class="overlay" id="loginOverlay">
  <form class="glass modal" id="loginForm" style="max-width:390px">
    <div class="modal-head">
      <h3>Unlock Remote Control</h3>
    </div>
    <p style="margin:0;color:var(--muted);font-size:13px">Enter the PIN or password configured in Water Drive Live Settings.</p>
    <div class="field">
      <label for="pinInput">PIN / Password</label>
      <input type="password" id="pinInput" autocomplete="current-password" placeholder="Enter PIN or password" required>
    </div>
    <div class="err-text hidden" id="loginErr"></div>
    <div class="modal-actions">
      <button type="button" class="ghost" id="usePreviewBtn">Try Preview Mode</button>
      <button type="submit" class="primary">Unlock</button>
    </div>
  </form>
</div>

<!-- Quick-Add Torrent Modal -->
<div class="overlay" id="addModal">
  <form class="glass modal" id="addForm">
    <div class="modal-head">
      <h3>Add Torrent</h3>
      <button type="button" class="ghost icon-only" id="closeAddModal" aria-label="Close modal">✕</button>
    </div>
    <div class="field">
      <label for="magnetInput">Magnet Link, Infohash, or .torrent URL</label>
      <textarea id="magnetInput" placeholder="magnet:?xt=urn:btih:... or https://.../release.torrent"></textarea>
    </div>
    <div class="grid2">
      <div class="field">
        <label for="driveSelect">Target Cloud Drive</label>
        <select id="driveSelect"></select>
      </div>
      <div class="field">
        <label for="cloudPathInput">Cloud Folder</label>
        <input type="text" id="cloudPathInput" value="/Torrents" placeholder="/Torrents">
      </div>
    </div>
    <div class="grid2">
      <div class="field">
        <label for="nameInput">Display Label (optional)</label>
        <input type="text" id="nameInput" placeholder="Auto-detected if blank">
      </div>
      <div class="field">
        <label>.torrent File</label>
        <div class="dropzone" id="dropzone">
          <span id="fileLabel" style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap">Drop .torrent</span>
          <input type="file" id="torrentFileInput" accept=".torrent,application/x-bittorrent" class="hidden">
          <button type="button" class="sm ghost" id="pickFileBtn">Browse</button>
        </div>
      </div>
    </div>
    <div class="modal-actions">
      <button type="button" class="ghost" id="clearFormBtn">Clear</button>
      <button type="submit" class="primary" id="addSubmitBtn">Start Download</button>
    </div>
  </form>
</div>

<main class="shell">
  <!-- 1. Top Navigation Bar -->
  <header class="glass topbar">
    <div class="brand">
      <div class="brand-badge" aria-hidden="true">
        <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="#FFFFFF" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round">
          <path d="M12 3v12"/>
          <path d="m7 10 5 5 5-5"/>
          <path d="M5 19h14"/>
        </svg>
      </div>
      <div class="brand-text">
        <span class="brand-title">Water Drive Live</span>
        <span class="brand-sub" id="connSub">Liquid Glass Torrent Manager</span>
      </div>
    </div>
    <div class="nav-right">
      <div class="status-pill" id="connPill">
        <span class="pulse-dot" id="connDot"></span>
        <span id="connText">Connecting…</span>
      </div>
      <button type="button" class="ghost sm" id="modeToggleBtn" title="Switch between live phone API and simulated preview">Preview</button>
      <button type="button" class="ghost sm hidden" id="logoutBtn">Lock</button>
      <button type="button" class="primary" id="openAddModal">+ Add Torrent</button>
    </div>
  </header>

  <!-- 2. Hero Glass Summary Card -->
  <section class="glass hero" aria-label="Speed and peer summary">
    <div class="hero-head">
      <span class="eyebrow">Live Transfer Telemetry</span>
      <div class="hero-chips">
        <span class="chip" id="statStorage">Sandbox: —</span>
        <span class="chip" id="statFree">Free: —</span>
        <span class="chip" id="defaultsBadge">Cloud Sync Ready</span>
      </div>
    </div>
    <div class="metrics-grid">
      <div class="metric-box">
        <div class="metric-top">
          <span class="metric-label">Download Speed</span>
          <span class="glow-icon cyan" aria-hidden="true">
            <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="#7DD3FC" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 4v12"/><path d="m7 11 5 5 5-5"/><path d="M5 20h14"/></svg>
          </span>
        </div>
        <div class="metric-value" id="heroDl">0 B/s</div>
        <svg class="spark" id="sparkDl" viewBox="0 0 240 44" preserveAspectRatio="none"></svg>
        <div class="metric-foot">
          <span id="heroDlPeak">Peak: 0 B/s</span>
          <span id="heroDlCount">0 active</span>
        </div>
      </div>

      <div class="metric-box">
        <div class="metric-top">
          <span class="metric-label">Upload Speed</span>
          <span class="glow-icon violet" aria-hidden="true">
            <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="#DDD6FE" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 20V8"/><path d="m7 13 5-5 5 5"/><path d="M5 4h14"/></svg>
          </span>
        </div>
        <div class="metric-value" id="heroUl">0 B/s</div>
        <svg class="spark" id="sparkUl" viewBox="0 0 240 44" preserveAspectRatio="none"></svg>
        <div class="metric-foot">
          <span id="heroUlPeak">Peak: 0 B/s</span>
          <span id="heroUlMode">Cloud + Swarm</span>
        </div>
      </div>

      <div class="metric-box">
        <div class="metric-top">
          <span class="metric-label">Active Peers</span>
          <span class="glow-icon emerald" aria-hidden="true">
            <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="#6EE7B7" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><circle cx="9" cy="7" r="3"/><circle cx="17" cy="9" r="2.5"/><path d="M3 19a6 6 0 0 1 12 0"/><path d="M15 19a4.5 4.5 0 0 1 6 0"/></svg>
          </span>
        </div>
        <div class="metric-value" id="heroPeers">0</div>
        <svg class="spark" id="sparkPeers" viewBox="0 0 240 44" preserveAspectRatio="none"></svg>
        <div class="metric-foot">
          <span id="heroSeeds">Seeds: 0</span>
          <span id="heroQueue">Queue: 0</span>
        </div>
      </div>
    </div>
  </section>

  <!-- 3. Auto-Restart Speed Rule Panel (Smart Speed Watchdog) -->
  <section class="glass watchdog" aria-label="Smart Speed Watchdog">
    <div class="watchdog-top">
      <div class="watchdog-title-group">
        <span class="glow-icon amber" aria-hidden="true">
          <svg width="19" height="19" viewBox="0 0 24 24" fill="none" stroke="#FDE68A" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z"/><path d="M12 8v4"/><path d="M12 16h.01"/></svg>
        </span>
        <div>
          <h2>Smart Speed Watchdog</h2>
          <p>Automatically stop &amp; restart stalled torrents when download speed drops below your threshold.</p>
        </div>
      </div>
      <label class="toggle-wrap" for="watchdogToggle">
        <span class="toggle-state on" id="watchdogToggleLabel">ENABLED</span>
        <span class="switch">
          <input type="checkbox" id="watchdogToggle" checked>
          <span class="switch-track"><span class="switch-thumb"></span></span>
        </span>
      </label>
    </div>

    <div class="watchdog-controls">
      <div class="control-card">
        <div class="control-row">
          <span class="control-label">Minimum Speed Threshold</span>
          <span class="threshold-pill" id="thresholdReadout">25 KB/s</span>
        </div>
        <input type="range" class="capsule-slider" id="thresholdSlider" min="10" max="50" step="1" value="25" aria-label="Minimum speed threshold in KB/s">
        <div class="slider-scale">
          <span>10 KB/s</span>
          <span>20</span>
          <span>30</span>
          <span>40</span>
          <span>50 KB/s</span>
        </div>
      </div>

      <div class="control-card">
        <div class="control-row">
          <span class="control-label">Cooldown Timer</span>
          <span class="chip" id="cooldownReadout">30s check</span>
        </div>
        <div class="cooldown-pills" id="cooldownGroup">
          <button type="button" class="cooldown-pill" data-sec="15">15s</button>
          <button type="button" class="cooldown-pill active" data-sec="30">30s</button>
          <button type="button" class="cooldown-pill" data-sec="60">60s</button>
          <button type="button" class="cooldown-pill" data-sec="90">90s</button>
          <button type="button" class="cooldown-pill" data-sec="120">120s</button>
        </div>
      </div>
    </div>

    <div class="watchdog-live" id="watchdogLive">
      <div class="watchdog-live-left">
        <span class="pulse-dot live" id="watchdogDot"></span>
        <span class="watchdog-live-text" id="watchdogStatusText">Monitoring active downloads • Auto-restart below 25 KB/s</span>
      </div>
      <span class="chip" id="watchdogRestartCount">0 restarts</span>
    </div>
  </section>

  <!-- 4. Active Downloads List -->
  <section style="display:flex;flex-direction:column;gap:12px">
    <div class="section-head">
      <h2>Active Downloads</h2>
      <div class="section-meta">
        <span class="chip" id="torrentsCount">0 items</span>
        <button type="button" class="ghost sm" id="refreshBtn">Refresh</button>
      </div>
    </div>
    <div class="rows" id="torrentsList"></div>
  </section>

  <!-- Cloud Transfers (TeraBox Uploads) -->
  <section style="display:flex;flex-direction:column;gap:12px">
    <div class="section-head">
      <h2>Cloud Transfers</h2>
      <div class="section-meta">
        <span class="chip" id="transfersCount">0 items</span>
        <button type="button" class="ghost sm" id="clearFinishedBtn">Clear Finished</button>
      </div>
    </div>
    <div class="rows" id="transfersList"></div>
  </section>
</main>

<div class="toast" id="toast" role="status" aria-live="polite"></div>

<script>
(function(){
  "use strict";
  const SVG_NS = "http://www.w3.org/2000/svg";
  const HISTORY_LEN = 28;

  let authToken = "";
  let authRequired = false;
  let simMode = false;
  let pollTimer = null;
  let simTimer = null;
  let selectedTorrentFile = null;
  let lastDriveSig = "";
  let toastTimer = null;

  // Watchdog state
  let watchdog = {
    enabled: true,
    minSpeedKbps: 25,
    checkIntervalSec: 30,
    restartCount: 0,
    lastRestartMsg: "",
    lastRestartAt: 0
  };
  let watchdogSaveTimer = null;

  // Sparkline histories
  const histDl = new Array(HISTORY_LEN).fill(0);
  const histUl = new Array(HISTORY_LEN).fill(0);
  const histPeers = new Array(HISTORY_LEN).fill(0);
  let peakDl = 0;
  let peakUl = 0;

  // Simulated Preview dataset (used only in Preview Mode or when phone backend is unreachable)
  let simTick = 0;
  let simDrives = [
    {id: "tb_sim", label: "T: TeraBox", protocol: "TeraBox"},
    {id: "local_sim", label: "Local Sandbox", protocol: "Device"}
  ];
  let simTorrents = [
    {
      id: "sim_1",
      name: "Dune.Part.Two.2024.2160p.WEB-DL.mkv",
      state: "DOWNLOADING",
      badge: "DOWNLOADING",
      targetLabel: "T:/Torrents",
      downloadToCloud: true,
      progress: 0.64,
      totalBytes: 4294967296,
      downloadedBytes: 2748779069,
      downloadSpeedBps: 3850000,
      uploadSpeedBps: 640000,
      seeds: 34,
      peers: 18,
      baseDl: 3900000,
      baseUl: 680000,
      isStalled: false,
      lowTicks: 0,
      restartingTicks: 0,
      quarantinedCount: 0,
      errorMessage: ""
    },
    {
      id: "sim_2",
      name: "Cosmos.Possible.Worlds.S01.1080p.Batch",
      state: "DOWNLOADING",
      badge: "DOWNLOADING",
      targetLabel: "T:/Torrents",
      downloadToCloud: true,
      progress: 0.31,
      totalBytes: 8589934592,
      downloadedBytes: 2662879723,
      downloadSpeedBps: 19000,
      uploadSpeedBps: 210000,
      seeds: 6,
      peers: 11,
      baseDl: 18000,
      baseUl: 220000,
      isStalled: false,
      lowTicks: 0,
      restartingTicks: 0,
      quarantinedCount: 0,
      errorMessage: ""
    },
    {
      id: "sim_3",
      name: "Ubuntu.24.04.2.Desktop.amd64.iso",
      state: "UPLOADING",
      badge: "UPLOADING",
      targetLabel: "T:/Torrents",
      downloadToCloud: true,
      progress: 1.0,
      totalBytes: 6207569920,
      downloadedBytes: 6207569920,
      downloadSpeedBps: 0,
      uploadSpeedBps: 1420000,
      seeds: 52,
      peers: 24,
      baseDl: 0,
      baseUl: 1480000,
      isStalled: false,
      lowTicks: 0,
      restartingTicks: 0,
      quarantinedCount: 0,
      errorMessage: ""
    },
    {
      id: "sim_4",
      name: "Blender.Open.Movies.4K.Archive.tar",
      state: "COMPLETED",
      badge: "CLOUD DONE",
      targetLabel: "T:/Torrents",
      downloadToCloud: true,
      progress: 1.0,
      totalBytes: 2147483648,
      downloadedBytes: 2147483648,
      downloadSpeedBps: 0,
      uploadSpeedBps: 0,
      seeds: 14,
      peers: 0,
      baseDl: 0,
      baseUl: 0,
      isStalled: false,
      lowTicks: 0,
      restartingTicks: 0,
      quarantinedCount: 0,
      errorMessage: ""
    }
  ];
  let simTransfers = [
    {
      id: "tr_sim_1",
      fileName: "Ubuntu.24.04.2.Desktop.amd64.iso",
      status: "RUNNING",
      sourceLabel: "Sandbox",
      targetLabel: "T: TeraBox",
      targetPath: "/Torrents/Ubuntu.24.04.2.Desktop.amd64.iso",
      transferredBytes: 4221147545,
      totalBytes: 6207569920,
      speedBytesPerSec: 1420000,
      progress: 0.68,
      errorMessage: ""
    },
    {
      id: "tr_sim_2",
      fileName: "Dune.Part.Two.Sample.mkv",
      status: "COMPLETED",
      sourceLabel: "Sandbox",
      targetLabel: "T: TeraBox",
      targetPath: "/Torrents/Dune/Sample.mkv",
      transferredBytes: 125829120,
      totalBytes: 125829120,
      speedBytesPerSec: 0,
      progress: 1.0,
      errorMessage: ""
    }
  ];

  const $ = (id) => document.getElementById(id);

  function el(tag, attrs, ...children){
    const node = document.createElement(tag);
    if (attrs){
      for (const [k, v] of Object.entries(attrs)){
        if (k === "class") node.className = v;
        else if (k === "text") node.textContent = v;
        else if (k.startsWith("on") && typeof v === "function") node.addEventListener(k.slice(2), v);
        else if (v !== undefined && v !== null) node.setAttribute(k, String(v));
      }
    }
    for (const c of children){
      if (c === null || c === undefined) continue;
      node.appendChild(typeof c === "string" ? document.createTextNode(c) : c);
    }
    return node;
  }

  function svgEl(tag, attrs){
    const node = document.createElementNS(SVG_NS, tag);
    if (attrs){
      for (const [k, v] of Object.entries(attrs)) node.setAttribute(k, String(v));
    }
    return node;
  }

  function iconSvg(kind){
    const s = svgEl("svg", {width: 18, height: 18, viewBox: "0 0 24 24", fill: "none", "stroke-width": 2.1, "stroke-linecap": "round", "stroke-linejoin": "round"});
    const stroke = kind === "done" ? "#6EE7B7" : kind === "up" ? "#DDD6FE" : kind === "warn" ? "#FDE68A" : kind === "err" ? "#FECDD3" : kind === "paused" ? "rgba(255,255,255,0.75)" : "#7DD3FC";
    s.setAttribute("stroke", stroke);
    if (kind === "done"){
      s.appendChild(svgEl("path", {d: "M20 6 9 17l-5-5"}));
    } else if (kind === "up"){
      s.appendChild(svgEl("path", {d: "M12 19V7"}));
      s.appendChild(svgEl("path", {d: "m7 12 5-5 5 5"}));
    } else if (kind === "warn"){
      s.appendChild(svgEl("path", {d: "M21 12a9 9 0 1 1-3-6.7L21 8"}));
      s.appendChild(svgEl("path", {d: "M21 3v5h-5"}));
    } else if (kind === "paused"){
      s.appendChild(svgEl("rect", {x: 6, y: 5, width: 4, height: 14, rx: 1}));
      s.appendChild(svgEl("rect", {x: 14, y: 5, width: 4, height: 14, rx: 1}));
    } else if (kind === "err"){
      s.appendChild(svgEl("circle", {cx: 12, cy: 12, r: 9}));
      s.appendChild(svgEl("path", {d: "M12 8v5"}));
      s.appendChild(svgEl("path", {d: "M12 16h.01"}));
    } else {
      s.appendChild(svgEl("path", {d: "M12 5v12"}));
      s.appendChild(svgEl("path", {d: "m7 12 5 5 5-5"}));
    }
    return s;
  }

  function showToast(msg, isErr){
    const t = $("toast");
    t.textContent = msg;
    t.className = isErr ? "toast err" : "toast";
    t.style.display = "block";
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => { t.style.display = "none"; }, 3400);
  }

  function fmtBytes(b){
    const n = Number(b || 0);
    if (n <= 0) return "0 B";
    if (n >= 1073741824) return (n / 1073741824).toFixed(2) + " GB";
    if (n >= 1048576) return (n / 1048576).toFixed(1) + " MB";
    if (n >= 1024) return (n / 1024).toFixed(0) + " KB";
    return Math.round(n) + " B";
  }

  function fmtSpeed(bps){
    const n = Number(bps || 0);
    if (n <= 0) return "0 KB/s";
    if (n >= 1048576) return (n / 1048576).toFixed(2) + " MB/s";
    if (n >= 1024) return (n / 1024).toFixed(0) + " KB/s";
    return Math.round(n) + " B/s";
  }

  function pushHistory(arr, val){
    arr.push(Math.max(0, Number(val || 0)));
    if (arr.length > HISTORY_LEN) arr.shift();
  }

  function drawSparkline(svgId, values, strokeColor, fillTop, fillBottom, gradId){
    const svg = $(svgId);
    svg.textContent = "";
    const w = 240, h = 44, pad = 4;
    const maxVal = Math.max(10, ...values);
    const step = w / Math.max(1, values.length - 1);

    const defs = svgEl("defs");
    const grad = svgEl("linearGradient", {id: gradId, x1: "0%", y1: "0%", x2: "0%", y2: "100%"});
    grad.appendChild(svgEl("stop", {offset: "0%", "stop-color": fillTop, "stop-opacity": "0.42"}));
    grad.appendChild(svgEl("stop", {offset: "100%", "stop-color": fillBottom, "stop-opacity": "0.0"}));
    defs.appendChild(grad);
    svg.appendChild(defs);

    const pts = values.map((v, i) => {
      const x = (i * step).toFixed(1);
      const y = (h - pad - ((v / maxVal) * (h - pad * 2))).toFixed(1);
      return [x, y];
    });

    let lineD = "";
    for (let i = 0; i < pts.length; i++){
      if (i === 0) lineD += "M" + pts[i][0] + "," + pts[i][1];
      else {
        const px = Number(pts[i - 1][0]), py = Number(pts[i - 1][1]);
        const cx = Number(pts[i][0]), cy = Number(pts[i][1]);
        const mx = ((px + cx) / 2).toFixed(1);
        lineD += " C" + mx + "," + py + " " + mx + "," + cy + " " + cx + "," + cy;
      }
    }
    const areaD = lineD + " L" + w + "," + h + " L0," + h + " Z";
    svg.appendChild(svgEl("path", {d: areaD, fill: "url(#" + gradId + ")"}));
    svg.appendChild(svgEl("path", {d: lineD, fill: "none", stroke: strokeColor, "stroke-width": "2.2", "stroke-linecap": "round"}));
    if (pts.length){
      const last = pts[pts.length - 1];
      svg.appendChild(svgEl("circle", {cx: last[0], cy: last[1], r: 3.4, fill: "#FFFFFF", stroke: strokeColor, "stroke-width": 2}));
    }
  }

  function updateSliderVisual(){
    const slider = $("thresholdSlider");
    const val = Math.max(10, Math.min(50, Number(slider.value || 25)));
    const pct = ((val - 10) / 40) * 100;
    slider.style.setProperty("--pct", pct + "%");
    $("thresholdReadout").textContent = val + " KB/s";
  }

  function syncWatchdogUi(stalledCount, activeStalledName){
    $("watchdogToggle").checked = !!watchdog.enabled;
    const lbl = $("watchdogToggleLabel");
    lbl.textContent = watchdog.enabled ? "ENABLED" : "OFF";
    lbl.className = watchdog.enabled ? "toggle-state on" : "toggle-state";
    $("thresholdSlider").value = String(Math.max(10, Math.min(50, watchdog.minSpeedKbps)));
    updateSliderVisual();
    $("cooldownReadout").textContent = watchdog.checkIntervalSec + "s check";
    document.querySelectorAll(".cooldown-pill").forEach((btn) => {
      const sec = Number(btn.getAttribute("data-sec"));
      btn.classList.toggle("active", sec === watchdog.checkIntervalSec);
    });

    const live = $("watchdogLive");
    const dot = $("watchdogDot");
    const txt = $("watchdogStatusText");
    $("watchdogRestartCount").textContent = watchdog.restartCount + (watchdog.restartCount === 1 ? " restart" : " restarts");

    if (!watchdog.enabled){
      live.className = "watchdog-live off";
      dot.className = "pulse-dot";
      txt.textContent = "Auto-restart paused • Manual control only";
    } else if (stalledCount > 0 || (Date.now() - watchdog.lastRestartAt < 8000 && watchdog.lastRestartMsg)){
      live.className = "watchdog-live restarting";
      dot.className = "pulse-dot";
      txt.textContent = watchdog.lastRestartMsg || ("Auto-restarting stalled torrent: " + (activeStalledName || "queued"));
    } else {
      live.className = "watchdog-live";
      dot.className = "pulse-dot live";
      txt.textContent = "Monitoring active downloads • Auto-restart below " + watchdog.minSpeedKbps + " KB/s (" + watchdog.checkIntervalSec + "s cooldown)";
    }
  }

  async function saveWatchdogConfig(){
    if (simMode){
      showToast("Watchdog updated: " + (watchdog.enabled ? "<" + watchdog.minSpeedKbps + " KB/s • " + watchdog.checkIntervalSec + "s" : "Disabled"));
      syncWatchdogUi(0, "");
      return;
    }
    try {
      const r = await apiFetch("/api/watchdog", {
        method: "POST",
        headers: {"Content-Type": "application/json"},
        body: JSON.stringify({
          enabled: watchdog.enabled,
          minSpeedKbps: watchdog.minSpeedKbps,
          checkIntervalSec: watchdog.checkIntervalSec
        })
      });
      showToast(r.message || "Watchdog saved");
    } catch (e){
      if (e.message !== "Unauthorized") showToast(e.message, true);
    }
  }

  function scheduleWatchdogSave(){
    clearTimeout(watchdogSaveTimer);
    watchdogSaveTimer = setTimeout(saveWatchdogConfig, 220);
  }

  function apiHeaders(extra){
    const h = Object.assign({"X-Requested-With": "AirMountRemote"}, extra || {});
    if (authToken) h["Authorization"] = "Bearer " + authToken;
    return h;
  }

  async function apiFetch(path, opts){
    const o = Object.assign({}, opts || {});
    o.headers = apiHeaders(o.headers);
    const res = await fetch(path, o);
    if (res.status === 401){
      authToken = "";
      showLogin("PIN/password required or session expired.");
      throw new Error("Unauthorized");
    }
    const text = await res.text();
    let data = {};
    try { data = text ? JSON.parse(text) : {}; } catch (_) {}
    if (!res.ok) throw new Error(data.error || ("HTTP " + res.status));
    return data;
  }

  function showLogin(msg){
    $("loginOverlay").classList.add("show");
    $("logoutBtn").classList.add("hidden");
    const err = $("loginErr");
    if (msg){ err.textContent = msg; err.classList.remove("hidden"); }
    else err.classList.add("hidden");
    setTimeout(() => $("pinInput").focus(), 40);
  }

  function hideLogin(){
    $("loginOverlay").classList.remove("show");
    $("loginErr").classList.add("hidden");
    if (authRequired && !simMode) $("logoutBtn").classList.remove("hidden");
  }

  function renderDrives(drives, defaultId){
    const sel = $("driveSelect");
    const sig = drives.map((d) => d.id + ":" + d.label).join("|") + "#" + (defaultId || "");
    if (sig === lastDriveSig) return;
    const prev = sel.value;
    lastDriveSig = sig;
    sel.textContent = "";
    if (!drives.length){
      sel.appendChild(el("option", {value: "", text: "No cloud drive connected"}));
      return;
    }
    for (const d of drives){
      sel.appendChild(el("option", {value: d.id, text: d.label + " (" + d.protocol + ")"}));
    }
    if (prev && drives.some((d) => d.id === prev)) sel.value = prev;
    else if (defaultId && drives.some((d) => d.id === defaultId)) sel.value = defaultId;
  }

  function statusVisual(t){
    const st = String(t.state || "").toUpperCase();
    const b = String(t.badge || "").toUpperCase();
    if (t.isStalled || t.restartingTicks > 0) return {icon: "warn", badge: "b-warn", fill: "progress-fill warn active", label: "RESTARTING"};
    if (st === "COMPLETED" || b.includes("CLOUD DONE") || b === "DONE") return {icon: "done", badge: "b-done", fill: "progress-fill done", label: t.badge || "COMPLETED"};
    if (st === "UPLOADING" || b.includes("UPLOAD")) return {icon: "up", badge: "b-up", fill: "progress-fill up active", label: t.badge || "UPLOADING"};
    if (st === "ERROR" || b.includes("FAIL")) return {icon: "err", badge: "b-err", fill: "progress-fill err", label: t.badge || "ERROR"};
    if (st === "PAUSED_CAP") return {icon: "paused", badge: "b-warn", fill: "progress-fill warn", label: t.badge || "Waiting for Upload Buffer to Free Space"};
    if (st === "PAUSED") return {icon: "paused", badge: "b-paused", fill: "progress-fill", label: t.badge || "PAUSED"};
    return {icon: "dl", badge: "b-dl", fill: "progress-fill active", label: t.badge || "DOWNLOADING"};
  }

  function renderTorrents(items){
    const box = $("torrentsList");
    $("torrentsCount").textContent = items.length + (items.length === 1 ? " item" : " items");
    box.textContent = "";
    if (!items.length){
      box.appendChild(el("div", {class: "empty", text: "No torrents in queue. Tap + Add Torrent above to begin."}));
      return;
    }
    for (const t of items){
      const pct = Math.max(0, Math.min(100, (t.progress || 0) * 100));
      const pctLabel = pct >= 99.9 ? "100%" : pct.toFixed(1) + "%";
      const vis = statusVisual(t);
      const st = String(t.state || "").toUpperCase();
      const iconTone = vis.icon === "done" ? "emerald" : vis.icon === "up" ? "violet" : vis.icon === "warn" ? "amber" : vis.icon === "err" ? "rose" : "cyan";

      const btns = el("div", {class: "dl-actions"});
      if (st === "PAUSED" || st === "PAUSED_CAP" || st === "ERROR"){
        btns.appendChild(el("button", {type: "button", class: "sm emerald", text: "Resume", onclick: () => torrentAction(t.id, "resume")}));
      } else if (st !== "COMPLETED"){
        btns.appendChild(el("button", {type: "button", class: "sm ghost", text: "Pause", onclick: () => torrentAction(t.id, "pause")}));
      }
      if (st !== "COMPLETED"){
        btns.appendChild(el("button", {type: "button", class: "sm amber", text: "Restart", onclick: () => torrentAction(t.id, "restart")}));
      }
      if (!simMode && t.downloadToCloud && (t.quarantinedCount > 0 || st === "UPLOADING" || st === "ERROR") && st !== "COMPLETED"){
        btns.appendChild(el("button", {type: "button", class: "sm ghost", text: "Retry Cloud", onclick: () => torrentAction(t.id, "retry_upload")}));
      }
      btns.appendChild(el("button", {type: "button", class: "sm danger", text: "Delete", onclick: () => {
        if (simMode || confirm("Delete '" + t.name + "' from phone and queue?")) torrentAction(t.id, "delete");
      }}));

      const titleLine = el("div", {class: "dl-title-line"},
        el("span", {class: "dl-name", text: t.name}),
        el("span", {class: "badge " + vis.badge, text: vis.label})
      );
      if (t.quarantinedCount > 0){
        titleLine.appendChild(el("span", {class: "badge b-err", text: t.quarantinedCount + " failed"}));
      }

      const row = el("article", {class: (t.isStalled || t.restartingTicks > 0) ? "dl-row stalled" : "dl-row"},
        el("div", {class: "dl-main"},
          el("div", {class: "glow-icon " + iconTone, "aria-hidden": "true"}, iconSvg(vis.icon)),
          el("div", {class: "dl-info"},
            titleLine,
            el("div", {class: "dl-sub", text: (t.targetLabel || "Cloud") + " • " + fmtBytes(t.downloadedBytes) + " / " + fmtBytes(t.totalBytes) + " (" + pctLabel + ")"})
          ),
          el("div", {class: "dl-speed"},
            el("span", {class: "dl-speed-main", text: st === "UPLOADING" ? ("↑ " + fmtSpeed(t.uploadSpeedBps)) : ("↓ " + fmtSpeed(t.downloadSpeedBps))}),
            el("span", {class: "dl-speed-sub", text: st === "UPLOADING" ? "Uploading" : ("↑ " + fmtSpeed(t.uploadSpeedBps))})
          )
        ),
        el("div", {class: "progress-track"},
          el("div", {class: vis.fill, style: "width:" + pct.toFixed(1) + "%"})
        ),
        el("div", {class: "dl-foot"},
          el("span", {class: "dl-stats", text: "Seeds: " + (t.seeds || 0) + "  •  Peers: " + (t.peers || 0) + (t.restartingTicks > 0 ? "  •  Watchdog restarting…" : "")}),
          btns
        )
      );
      if (t.errorMessage) row.appendChild(el("div", {class: "err-text", text: t.errorMessage}));
      box.appendChild(row);
    }
  }

  function renderTransfers(items){
    const box = $("transfersList");
    $("transfersCount").textContent = items.length + (items.length === 1 ? " item" : " items");
    box.textContent = "";
    if (!items.length){
      box.appendChild(el("div", {class: "empty", text: "No cloud transfers queued. Finished downloads sync here automatically."}));
      return;
    }
    for (const tr of items){
      const pct = Math.max(0, Math.min(100, (tr.progress || 0) * 100));
      const st = String(tr.status || "").toUpperCase();
      const fillClass = st === "COMPLETED" ? "progress-fill done" : st === "FAILED" ? "progress-fill err" : "progress-fill up active";
      const iconKind = st === "COMPLETED" ? "done" : st === "FAILED" ? "err" : "up";
      const iconTone = st === "COMPLETED" ? "emerald" : st === "FAILED" ? "rose" : "violet";
      const badgeCls = st === "COMPLETED" ? "b-done" : st === "FAILED" ? "b-err" : "b-up";

      const btns = el("div", {class: "dl-actions"});
      if (st === "FAILED" || st === "CANCELLED"){
        btns.appendChild(el("button", {type: "button", class: "sm emerald", text: "Retry", onclick: () => transferAction(tr.id, "retry")}));
      }
      btns.appendChild(el("button", {type: "button", class: "sm danger", text: "Delete", onclick: () => transferAction(tr.id, "delete")}));

      const row = el("article", {class: "dl-row"},
        el("div", {class: "dl-main"},
          el("div", {class: "glow-icon " + iconTone, "aria-hidden": "true"}, iconSvg(iconKind)),
          el("div", {class: "dl-info"},
            el("div", {class: "dl-title-line"},
              el("span", {class: "dl-name", text: tr.fileName}),
              el("span", {class: "badge " + badgeCls, text: st})
            ),
            el("div", {class: "dl-sub", text: (tr.sourceLabel || "Sandbox") + " → " + (tr.targetLabel || "Cloud") + " • " + (tr.targetPath || "/Torrents")})
          ),
          el("div", {class: "dl-speed"},
            el("span", {class: "dl-speed-main", text: st === "RUNNING" ? ("↑ " + fmtSpeed(tr.speedBytesPerSec)) : (pct.toFixed(0) + "%")}),
            el("span", {class: "dl-speed-sub", text: fmtBytes(tr.transferredBytes) + " / " + fmtBytes(tr.totalBytes)})
          )
        ),
        el("div", {class: "progress-track"},
          el("div", {class: fillClass, style: "width:" + pct.toFixed(1) + "%"})
        ),
        el("div", {class: "dl-foot"},
          el("span", {class: "dl-stats", text: pct.toFixed(1) + "% synced"}),
          btns
        )
      );
      if (tr.errorMessage) row.appendChild(el("div", {class: "err-text", text: tr.errorMessage}));
      box.appendChild(row);
    }
  }

  function updateHeroMetrics(dlBps, ulBps, peers, seeds, activeCount, totalCount){
    peakDl = Math.max(peakDl, dlBps);
    peakUl = Math.max(peakUl, ulBps);
    pushHistory(histDl, dlBps);
    pushHistory(histUl, ulBps);
    pushHistory(histPeers, peers);

    $("heroDl").textContent = fmtSpeed(dlBps);
    $("heroUl").textContent = fmtSpeed(ulBps);
    $("heroPeers").textContent = String(peers);
    $("heroDlPeak").textContent = "Peak: " + fmtSpeed(peakDl);
    $("heroUlPeak").textContent = "Peak: " + fmtSpeed(peakUl);
    $("heroDlCount").textContent = activeCount + " active";
    $("heroSeeds").textContent = "Seeds: " + seeds;
    $("heroQueue").textContent = "Queue: " + totalCount;

    drawSparkline("sparkDl", histDl, "#38BDF8", "#38BDF8", "#2563EB", "gradDl");
    drawSparkline("sparkUl", histUl, "#A78BFA", "#A78BFA", "#7C3AED", "gradUl");
    drawSparkline("sparkPeers", histPeers, "#34D399", "#34D399", "#10B981", "gradPeers");
  }

  async function refreshStatus(){
    if (simMode) return;
    try {
      const data = await apiFetch("/api/status");
      $("connDot").className = "pulse-dot live";
      $("connText").textContent = "Live • Connected";
      $("connSub").textContent = data.serviceStatus || "Phone Engine Ready";
      $("statStorage").textContent = "Sandbox: " + fmtBytes(data.sandboxUsedBytes) + " / " + fmtBytes(data.sandboxCapBytes);
      $("statFree").textContent = "Free: " + fmtBytes(data.freeDiskBytes);
      $("defaultsBadge").textContent = data.autoUploadDeleteAfter ? "Auto-Upload + Cleanup" : "Auto-Upload (Keep Local)";

      const torrents = data.torrents || [];
      const activeCount = torrents.filter((t) => t.state === "DOWNLOADING" || t.state === "UPLOADING").length;
      const totalSeeds = torrents.reduce((s, t) => s + Number(t.seeds || 0), 0);
      const totalPeers = data.totalPeers !== undefined ? Number(data.totalPeers) : torrents.reduce((s, t) => s + Number(t.peers || 0) + Number(t.seeds || 0), 0);

      updateHeroMetrics(data.totalDownloadBps || 0, data.totalUploadBps || 0, totalPeers, totalSeeds, activeCount, torrents.length);

      if (data.watchdog){
        const wd = data.watchdog;
        watchdog.enabled = !!wd.enabled;
        watchdog.minSpeedKbps = Math.max(10, Math.min(50, Number(wd.minSpeedKbps || 25)));
        watchdog.checkIntervalSec = Number(wd.checkIntervalSec || 30);
        const stalledIds = wd.stalledIds || [];
        const stalledTor = torrents.find((t) => stalledIds.indexOf(t.id) >= 0);
        if (stalledTor){
          watchdog.lastRestartMsg = "Auto-restarting: " + stalledTor.name + " (< " + watchdog.minSpeedKbps + " KB/s)";
          watchdog.lastRestartAt = Date.now();
        }
        syncWatchdogUi(stalledIds.length, stalledTor ? stalledTor.name : "");
      }

      renderDrives(data.drives || [], data.defaultDriveId || "");
      renderTorrents(torrents);
      renderTransfers(data.transfers || []);
    } catch (e){
      if (e.message !== "Unauthorized"){
        $("connDot").className = "pulse-dot";
        $("connText").textContent = "Reconnecting…";
      }
    }
  }

  function stepSimulation(){
    simTick++;
    let dlSum = 0, ulSum = 0, peerSum = 0, seedSum = 0, activeCount = 0;
    let stalledCount = 0, stalledName = "";
    const thresholdBps = watchdog.minSpeedKbps * 1024;
    const triggerTicks = Math.max(3, Math.round(watchdog.checkIntervalSec / 10));

    for (const t of simTorrents){
      if (t.restartingTicks > 0){
        t.restartingTicks--;
        t.isStalled = true;
        t.downloadSpeedBps = 0;
        t.uploadSpeedBps = 0;
        stalledCount++;
        stalledName = t.name;
        if (t.restartingTicks === 0){
          t.isStalled = false;
          t.state = "DOWNLOADING";
          t.badge = "DOWNLOADING";
          t.baseDl = 1850000 + Math.random() * 1600000;
          t.downloadSpeedBps = t.baseDl;
          t.lowTicks = 0;
          showToast("Watchdog restarted: " + t.name);
        }
        continue;
      }

      if (t.state === "DOWNLOADING"){
        activeCount++;
        const wave = Math.sin((simTick + t.name.length) * 0.65) * 0.22 + (Math.random() - 0.5) * 0.16;
        // Periodically allow sim_2 to dip so user sees the Smart Speed Watchdog in action
        if (t.id === "sim_2" && simTick % 26 === 18) t.baseDl = 14000;
        t.downloadSpeedBps = Math.max(4096, Math.round(t.baseDl * (1 + wave)));
        t.uploadSpeedBps = Math.max(8192, Math.round(t.baseUl * (1 + wave * 0.7)));
        t.downloadedBytes = Math.min(t.totalBytes, t.downloadedBytes + t.downloadSpeedBps);
        t.progress = t.totalBytes > 0 ? t.downloadedBytes / t.totalBytes : 0;
        t.peers = Math.max(4, t.peers + (Math.random() > 0.6 ? 1 : Math.random() < 0.35 ? -1 : 0));

        if (watchdog.enabled && t.downloadSpeedBps < thresholdBps){
          t.lowTicks++;
          if (t.lowTicks >= triggerTicks){
            t.restartingTicks = 2;
            t.isStalled = true;
            t.lowTicks = 0;
            watchdog.restartCount++;
            watchdog.lastRestartAt = Date.now();
            watchdog.lastRestartMsg = "Auto-restarted " + t.name + " (dropped below " + watchdog.minSpeedKbps + " KB/s)";
            stalledCount++;
            stalledName = t.name;
          }
        } else {
          t.lowTicks = 0;
        }

        if (t.progress >= 1){
          t.progress = 1;
          t.downloadedBytes = t.totalBytes;
          t.state = "UPLOADING";
          t.badge = "UPLOADING";
          t.downloadSpeedBps = 0;
        }
      } else if (t.state === "UPLOADING"){
        activeCount++;
        const wave = Math.cos(simTick * 0.5) * 0.18 + (Math.random() - 0.5) * 0.12;
        t.downloadSpeedBps = 0;
        t.uploadSpeedBps = Math.max(120000, Math.round(t.baseUl * (1 + wave)));
      } else {
        t.downloadSpeedBps = 0;
        t.uploadSpeedBps = 0;
      }

      dlSum += t.downloadSpeedBps;
      ulSum += t.uploadSpeedBps;
      peerSum += t.peers;
      seedSum += t.seeds;
    }

    for (const tr of simTransfers){
      if (tr.status === "RUNNING"){
        const wave = 1 + (Math.random() - 0.5) * 0.18;
        tr.speedBytesPerSec = Math.round(1420000 * wave);
        tr.transferredBytes = Math.min(tr.totalBytes, tr.transferredBytes + tr.speedBytesPerSec);
        tr.progress = tr.totalBytes > 0 ? tr.transferredBytes / tr.totalBytes : 1;
        if (tr.progress >= 1){
          tr.status = "COMPLETED";
          tr.speedBytesPerSec = 0;
        }
      }
    }

    $("connDot").className = "pulse-dot sim";
    $("connText").textContent = "Preview • Simulated";
    $("connSub").textContent = "Simulated Live Speed Fluctuations";
    $("statStorage").textContent = "Sandbox: 2.84 / 6.5 GB";
    $("statFree").textContent = "Free: 11.4 GB";
    $("defaultsBadge").textContent = "Simulated Preview";
    $("modeToggleBtn").textContent = "Connect Live";

    renderDrives(simDrives, "tb_sim");
    updateHeroMetrics(dlSum, ulSum, peerSum, seedSum, activeCount, simTorrents.length);
    syncWatchdogUi(stalledCount, stalledName);
    renderTorrents(simTorrents);
    renderTransfers(simTransfers);
  }

  function enterSimMode(){
    simMode = true;
    hideLogin();
    clearInterval(pollTimer);
    clearInterval(simTimer);
    stepSimulation();
    simTimer = setInterval(stepSimulation, 1000);
  }

  function enterLiveMode(){
    simMode = false;
    clearInterval(simTimer);
    $("modeToggleBtn").textContent = "Preview";
    refreshStatus();
    clearInterval(pollTimer);
    pollTimer = setInterval(() => {
      if (!simMode && (!authRequired || authToken)) refreshStatus();
    }, 2000);
  }

  async function torrentAction(id, action){
    if (simMode){
      const idx = simTorrents.findIndex((x) => x.id === id);
      if (idx < 0) return;
      const t = simTorrents[idx];
      if (action === "pause"){
        t.state = "PAUSED"; t.badge = "PAUSED"; t.downloadSpeedBps = 0; t.uploadSpeedBps = 0; t.restartingTicks = 0; t.isStalled = false;
        showToast("Paused: " + t.name);
      } else if (action === "resume"){
        t.state = t.progress >= 1 ? "UPLOADING" : "DOWNLOADING";
        t.badge = t.state;
        if (t.baseDl < 50000) t.baseDl = 1800000;
        showToast("Resumed: " + t.name);
      } else if (action === "restart"){
        t.restartingTicks = 2; t.isStalled = true; t.downloadSpeedBps = 0;
        watchdog.restartCount++;
        watchdog.lastRestartAt = Date.now();
        watchdog.lastRestartMsg = "Manual stop & start: " + t.name;
        showToast("Restarting: " + t.name);
      } else if (action === "delete"){
        simTorrents.splice(idx, 1);
        showToast("Removed from preview queue");
      }
      renderTorrents(simTorrents);
      return;
    }
    try {
      const r = await apiFetch("/api/torrents/action", {
        method: "POST",
        headers: {"Content-Type": "application/json"},
        body: JSON.stringify({id, action})
      });
      showToast(r.message || "Done");
      await refreshStatus();
    } catch (e){
      if (e.message !== "Unauthorized") showToast(e.message, true);
    }
  }

  async function transferAction(id, action){
    if (simMode){
      if (action === "clear_finished"){
        simTransfers = simTransfers.filter((tr) => tr.status !== "COMPLETED");
        showToast("Cleared finished transfers");
      } else if (action === "delete"){
        simTransfers = simTransfers.filter((tr) => tr.id !== id);
        showToast("Removed transfer");
      }
      renderTransfers(simTransfers);
      return;
    }
    try {
      const r = await apiFetch("/api/transfers/action", {
        method: "POST",
        headers: {"Content-Type": "application/json"},
        body: JSON.stringify({id, action})
      });
      showToast(r.message || "Updated");
      await refreshStatus();
    } catch (e){
      if (e.message !== "Unauthorized") showToast(e.message, true);
    }
  }

  // Watchdog interactions
  $("watchdogToggle").addEventListener("change", (ev) => {
    watchdog.enabled = !!ev.target.checked;
    syncWatchdogUi(0, "");
    saveWatchdogConfig();
  });
  $("thresholdSlider").addEventListener("input", (ev) => {
    watchdog.minSpeedKbps = Math.max(10, Math.min(50, Number(ev.target.value || 25)));
    updateSliderVisual();
    syncWatchdogUi(0, "");
    scheduleWatchdogSave();
  });
  document.querySelectorAll(".cooldown-pill").forEach((btn) => {
    btn.addEventListener("click", () => {
      watchdog.checkIntervalSec = Number(btn.getAttribute("data-sec") || 30);
      syncWatchdogUi(0, "");
      saveWatchdogConfig();
    });
  });

  // Modal & Form handlers
  function openAddModal(){ $("addModal").classList.add("show"); setTimeout(() => $("magnetInput").focus(), 40); }
  function closeAddModal(){ $("addModal").classList.remove("show"); }
  $("openAddModal").addEventListener("click", openAddModal);
  $("closeAddModal").addEventListener("click", closeAddModal);
  $("addModal").addEventListener("click", (e) => { if (e.target === $("addModal")) closeAddModal(); });

  function setSelectedFile(file){
    selectedTorrentFile = file || null;
    $("fileLabel").textContent = file ? (file.name + " (" + fmtBytes(file.size) + ")") : "Drop .torrent";
  }
  $("pickFileBtn").addEventListener("click", () => $("torrentFileInput").click());
  $("torrentFileInput").addEventListener("change", (ev) => setSelectedFile(ev.target.files && ev.target.files[0]));
  const dz = $("dropzone");
  dz.addEventListener("dragover", (e) => { e.preventDefault(); dz.classList.add("drag"); });
  dz.addEventListener("dragleave", () => dz.classList.remove("drag"));
  dz.addEventListener("drop", (e) => {
    e.preventDefault(); dz.classList.remove("drag");
    const f = e.dataTransfer && e.dataTransfer.files && e.dataTransfer.files[0];
    if (f) setSelectedFile(f);
  });
  $("clearFormBtn").addEventListener("click", () => {
    $("magnetInput").value = ""; $("nameInput").value = "";
    $("cloudPathInput").value = "/Torrents"; $("torrentFileInput").value = "";
    setSelectedFile(null);
  });

  $("addForm").addEventListener("submit", async (e) => {
    e.preventDefault();
    const targetDriveId = $("driveSelect").value;
    const cloudPath = $("cloudPathInput").value.trim() || "/Torrents";
    const name = $("nameInput").value.trim();
    const magnet = $("magnetInput").value.trim();
    if (!selectedTorrentFile && !magnet){
      showToast("Paste a magnet link / URL or choose a .torrent file.", true);
      return;
    }
    if (simMode){
      const label = name || (selectedTorrentFile ? selectedTorrentFile.name : "New.Torrent." + (simTorrents.length + 1) + ".mkv");
      simTorrents.unshift({
        id: "sim_" + Date.now(),
        name: label,
        state: "DOWNLOADING",
        badge: "DOWNLOADING",
        targetLabel: "T:" + cloudPath,
        downloadToCloud: true,
        progress: 0.02,
        totalBytes: 1850000000,
        downloadedBytes: 37000000,
        downloadSpeedBps: 2150000,
        uploadSpeedBps: 180000,
        seeds: 22,
        peers: 14,
        baseDl: 2200000,
        baseUl: 190000,
        isStalled: false,
        lowTicks: 0,
        restartingTicks: 0,
        quarantinedCount: 0,
        errorMessage: ""
      });
      closeAddModal();
      $("clearFormBtn").click();
      showToast("Added to preview: " + label);
      renderTorrents(simTorrents);
      return;
    }
    const btn = $("addSubmitBtn");
    btn.disabled = true;
    try {
      let r;
      if (selectedTorrentFile){
        const fd = new FormData();
        fd.append("file", selectedTorrentFile);
        fd.append("name", name);
        fd.append("targetDriveId", targetDriveId);
        fd.append("cloudPath", cloudPath);
        r = await apiFetch("/api/torrents/upload", {method: "POST", body: fd});
      } else {
        r = await apiFetch("/api/torrents/add", {
          method: "POST",
          headers: {"Content-Type": "application/json"},
          body: JSON.stringify({magnet, name, targetDriveId, cloudPath, fastestFirst: true, sequential: false})
        });
      }
      showToast(r.message || "Torrent added");
      closeAddModal();
      $("clearFormBtn").click();
      await refreshStatus();
    } catch (err){
      if (err.message !== "Unauthorized") showToast(err.message, true);
    } finally {
      btn.disabled = false;
    }
  });

  $("refreshBtn").addEventListener("click", () => { if (simMode) stepSimulation(); else refreshStatus(); });
  $("clearFinishedBtn").addEventListener("click", () => transferAction("", "clear_finished"));
  $("modeToggleBtn").addEventListener("click", () => { if (simMode) enterLiveMode(); else enterSimMode(); });
  $("usePreviewBtn").addEventListener("click", enterSimMode);
  $("logoutBtn").addEventListener("click", async () => {
    try { await apiFetch("/api/logout", {method: "POST"}); } catch (_) {}
    authToken = ""; showLogin("");
  });

  $("loginForm").addEventListener("submit", async (e) => {
    e.preventDefault();
    const pin = $("pinInput").value;
    try {
      const res = await fetch("/api/login", {
        method: "POST",
        headers: {"Content-Type": "application/json", "X-Requested-With": "AirMountRemote"},
        body: JSON.stringify({pin})
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) throw new Error(data.error || "Invalid PIN/password");
      authToken = data.token || "";
      $("pinInput").value = "";
      hideLogin();
      enterLiveMode();
    } catch (err){
      $("loginErr").textContent = err.message;
      $("loginErr").classList.remove("hidden");
    }
  });

  async function boot(){
    updateSliderVisual();
    syncWatchdogUi(0, "");
    try {
      const res = await fetch("/api/auth/status", {headers: {"X-Requested-With": "AirMountRemote"}});
      if (!res.ok) throw new Error("No backend");
      const data = await res.json();
      authRequired = !!data.authRequired;
      if (authRequired) showLogin("");
      else { hideLogin(); enterLiveMode(); }
    } catch (_){
      // Automatically activate simulated preview mode when opened standalone without phone server
      enterSimMode();
    }
  }
  boot();
})();
</script>
</body>
</html>
""".trimIndent()
}
