scoreboard players set #ten conf_t 10
scoreboard players operation #ord_near conf_sel *= #ten conf_t
execute if entity @s[tag=m_east] run scoreboard players add #ord_near conf_sel 1
execute if entity @s[tag=m_west] run scoreboard players add #ord_near conf_sel 2
execute if entity @s[tag=m_south] run scoreboard players add #ord_near conf_sel 3
