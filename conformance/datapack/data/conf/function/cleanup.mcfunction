# Cleanup previous conformance run state cleanly
kill @e[tag=conf_ent]
team remove conf_red
team remove conf_blue
scoreboard objectives remove conf_s
scoreboard objectives remove conf_t
scoreboard objectives remove conf_res
scoreboard objectives remove conf_ret
scoreboard objectives remove conf_macro
scoreboard objectives remove conf_sel
scoreboard objectives remove conf_nbt
scoreboard objectives remove conf_pred
scoreboard objectives remove conf_loop
scoreboard objectives remove conf_spill
scoreboard objectives remove conf_dyn
data remove storage conf:st root
data remove storage conf:st macro
data remove storage conf:st store
data remove storage conf:st nbt
