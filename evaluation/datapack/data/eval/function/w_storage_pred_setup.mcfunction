function eval:init_common
kill @e[tag=eval_ent]
setblock 0 63 0 minecraft:stone
summon minecraft:marker 0.5 64.0 0.5 {Tags:["eval_ent","eval_pred_ent"]}
scoreboard players set @e[tag=eval_pred_ent] eval_s 25
data merge storage eval:st {root:{a:1,b:2,nested:{x:10,y:20},arr:[1,2,3]}}
scoreboard players set #sp_acc eval_s 0
scoreboard players set #ck_storage_pred eval_ck 0
