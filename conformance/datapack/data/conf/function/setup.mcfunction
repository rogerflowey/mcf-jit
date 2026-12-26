# Ensure chunks around (0, 64, 0) are loaded regardless of random world spawn!
forceload add -16 -16 16 16

# Deterministic world, scoreboard, team, block, storage, and entity setup
scoreboard objectives add conf_s dummy
scoreboard objectives add conf_t dummy
scoreboard objectives add conf_res dummy
scoreboard objectives add conf_ret dummy
scoreboard objectives add conf_macro dummy
scoreboard objectives add conf_sel dummy
scoreboard objectives add conf_nbt dummy
scoreboard objectives add conf_pred dummy
scoreboard objectives add conf_loop dummy
scoreboard objectives add conf_spill dummy
scoreboard objectives add conf_dyn trigger

team add conf_red
team add conf_blue

# Deterministic 3x3 block platform around (0, 64, 0)
fill -2 63 -2 2 63 2 minecraft:stone
fill -2 64 -2 2 66 2 minecraft:air
setblock 0 64 0 minecraft:stone
setblock 1 64 0 minecraft:gold_block
setblock -1 64 0 minecraft:air

# Spawn deterministic entity roster including equidistant tie-break pairs!
summon minecraft:marker 2 64 0 {Tags:["conf_ent","conf_a","conf_tie","m_east"],NoGravity:1b,Invulnerable:1b,Silent:1b}
summon minecraft:marker -2 64 0 {Tags:["conf_ent","conf_a","conf_tie","m_west"],NoGravity:1b,Invulnerable:1b,Silent:1b}
summon minecraft:marker 0 64 2 {Tags:["conf_ent","conf_a","conf_b","conf_tie","m_south"],NoGravity:1b,Silent:1b}
summon minecraft:armor_stand 0 64 -4 {Tags:["conf_ent","conf_b","as_north"],NoGravity:1b,Invulnerable:1b,Silent:1b}
summon minecraft:pig 3 64 4 {Tags:["conf_ent","conf_a","pig_se"],NoGravity:1b,Silent:1b,NoAI:1b}
summon minecraft:villager -3 64 -4 {Tags:["conf_ent","conf_b","vil_nw"],NoGravity:1b,Silent:1b,NoAI:1b,CustomName:'{"translate":"conf.named_villager"}',VillagerData:{level:2,profession:"minecraft:librarian",type:"minecraft:plains"}}
summon minecraft:zombie 5 64 0 {Tags:["conf_ent","conf_mob","zom_e"],NoGravity:1b,Silent:1b,NoAI:1b}
summon minecraft:item_display 1 65 1 {Tags:["conf_ent","conf_disp","disp_1"],NoGravity:1b,interpolation_duration:4}

# Assign deterministic scores & teams to entities
scoreboard players set @e[tag=conf_ent,type=minecraft:marker] conf_s 10
scoreboard players set @e[tag=conf_ent,type=minecraft:armor_stand] conf_s 25
scoreboard players set @e[tag=conf_ent,type=minecraft:pig] conf_s 5
scoreboard players set @e[tag=conf_ent,type=minecraft:villager] conf_s 15
scoreboard players set @e[tag=conf_ent,type=minecraft:zombie] conf_s 2

team join conf_red @e[tag=conf_ent,type=minecraft:marker]
team join conf_blue @e[tag=conf_ent,type=minecraft:armor_stand]
team join conf_blue @e[tag=conf_ent,type=minecraft:villager]

# Seed initial storage
data merge storage conf:st {root:{a:7,b:13,arr:[10,20,30]},macro:{},store:{},nbt:{}}
