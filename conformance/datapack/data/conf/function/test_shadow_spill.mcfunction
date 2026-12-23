# Stage 3B Shadow Spill Frame + MixinScoreboard drain test
scoreboard players set #sp_a conf_spill 10
scoreboard players set #sp_b conf_spill 20
scoreboard players add #sp_a conf_spill 5

# Trigger opaque/function callbacks that read AND mutate promoted scores mid-function
execute run function conf:spill_cb
scoreboard players add #sp_a conf_spill 3

# Trigger direct scoreboard list (reads scoreboard through Vanilla MixinScoreboard)
scoreboard players list #sp_a
scoreboard players add #sp_b conf_spill 7

# Trigger objective creation mid-function (tests MixinScoreboard.addObjective drain!)
scoreboard objectives add conf_tmp_obj dummy
scoreboard players set #sp_c conf_tmp_obj 123
execute store result score #sp_copied conf_spill run scoreboard players get #sp_c conf_tmp_obj
scoreboard objectives remove conf_tmp_obj
scoreboard players operation #sp_a conf_spill += #sp_b conf_spill
