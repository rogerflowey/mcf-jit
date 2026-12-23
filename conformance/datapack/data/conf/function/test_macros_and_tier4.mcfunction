# Macros + Tier-4 Packrat Fusion (called enough times to warm up into compiled Tier-4 HiddenClasses!)
scoreboard players set #m_acc conf_macro 0

# Polymorphic numeric args (Int, Double, Float, -0.0, String)
function conf:macro_score {h:"#m_acc",obj:"conf_macro",v:5}
function conf:macro_score {h:"#m_acc",obj:"conf_macro",v:12}
function conf:macro_score {h:"#m_acc",obj:"conf_macro",v:7}
function conf:macro_score {h:"#m_acc",obj:"conf_macro",v:3}
function conf:macro_score {h:"#m_acc",obj:"conf_macro",v:9}
function conf:macro_score {h:"#m_acc",obj:"conf_macro",v:11}

# SNBT compound merge with double/float/string interpolation (including -0.0 and 0.125!)
function conf:macro_merge {key:"m1",num:10,dbl:0.125d,lbl:"alpha"}
function conf:macro_merge {key:"m2",num:-3,dbl:-0.0d,lbl:"beta"}
function conf:macro_merge {key:"m3",num:42,dbl:1.5d,lbl:"gamma"}
function conf:macro_merge {key:"m4",num:7,dbl:0.25d,lbl:"delta"}
function conf:macro_merge {key:"m5",num:99,dbl:2.5d,lbl:"eps"}

# Dynamic coordinate macro
scoreboard players set #m_pos_hits conf_macro 0
function conf:macro_pos {dx:0,dy:0,dz:0}
function conf:macro_pos {dx:1,dy:0,dz:0}
function conf:macro_pos {dx:-1,dy:0,dz:0}
function conf:macro_pos {dx:0,dy:-1,dz:0}
function conf:macro_pos {dx:0,dy:0,dz:0}

# Dynamic NBT path macro
function conf:macro_path {p:"macro.p1",v:101}
function conf:macro_path {p:"macro.p2",v:202}
function conf:macro_path {p:"macro.nested.x",v:303}
function conf:macro_path {p:"macro.p1",v:404}
function conf:macro_path {p:"macro.p2",v:505}

# Dynamic command-verb macro (triggers Packrat + Tier-4 Fused Macro compilation & execution!)
scoreboard players set #m_dyn conf_macro 0
function conf:macro_dyn {lo:0,hi:100,op:"add",val:3}
function conf:macro_dyn {lo:0,hi:100,op:"add",val:5}
function conf:macro_dyn {lo:0,hi:100,op:"add",val:7}
function conf:macro_dyn {lo:0,hi:100,op:"add",val:11}
function conf:macro_dyn {lo:0,hi:100,op:"add",val:13}
function conf:macro_dyn {lo:0,hi:100,op:"remove",val:4}
function conf:macro_dyn {lo:0,hi:100,op:"add",val:17}
function conf:macro_dyn {lo:0,hi:100,op:"add",val:19}
function conf:macro_dyn {lo:0,hi:100,op:"remove",val:2}
function conf:macro_dyn {lo:0,hi:100,op:"add",val:23}

# Standalone-hole polymorphic macro exceeding Vanilla's 8-entry LRU + Tier-4 promotion threshold (8)
scoreboard players set #m_t4 conf_macro 0
function conf:macro_t4 {op:"add",val:1}
function conf:macro_t4 {op:"add",val:2}
function conf:macro_t4 {op:"add",val:3}
function conf:macro_t4 {op:"add",val:4}
function conf:macro_t4 {op:"add",val:5}
function conf:macro_t4 {op:"add",val:6}
function conf:macro_t4 {op:"add",val:7}
function conf:macro_t4 {op:"add",val:8}
function conf:macro_t4 {op:"add",val:9}
function conf:macro_t4 {op:"add",val:10}
function conf:macro_t4 {op:"remove",val:3}
function conf:macro_t4 {op:"add",val:11}
function conf:macro_t4 {op:"add",val:12}
function conf:macro_t4 {op:"remove",val:2}
function conf:macro_t4 {op:"add",val:13}
function conf:macro_t4 {op:"add",val:14}
