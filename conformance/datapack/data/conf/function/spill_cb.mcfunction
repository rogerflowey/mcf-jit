# Reads and mutates promoted scores from inside a callback
scoreboard players operation #sp_seen conf_spill = #sp_a conf_spill
scoreboard players add #sp_a conf_spill 100
scoreboard players reset #sp_b conf_spill
scoreboard players set #sp_b conf_spill 50
