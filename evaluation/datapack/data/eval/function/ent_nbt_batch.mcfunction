execute store result score #nv1 eval_s if entity @e[tag=eval_vil,nbt={NoAI:1b,Invulnerable:1b}]
execute store result score #nv2 eval_s if entity @e[tag=eval_as,nbt={Invisible:1b,NoGravity:1b}]
execute store result score #nv3 eval_s run data get entity @e[tag=eval_vil,sort=nearest,limit=1] Health 10
execute store result score #nv4 eval_s run data get entity @e[tag=eval_as,sort=nearest,limit=1] Invulnerable
scoreboard players operation #nbt_acc eval_s += #nv1 eval_s
scoreboard players operation #nbt_acc eval_s += #nv2 eval_s
scoreboard players operation #nbt_acc eval_s += #nv3 eval_s
scoreboard players operation #nbt_acc eval_s += #nv4 eval_s
