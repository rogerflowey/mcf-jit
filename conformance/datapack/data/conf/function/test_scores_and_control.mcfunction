# 1. Scoreboard arithmetic, negative floor div/mod, reset, absent reads
scoreboard players set #x conf_s -7
scoreboard players set #y conf_s 3
scoreboard players set #div conf_s -7
scoreboard players operation #div conf_s /= #y conf_s
scoreboard players set #mod conf_s -7
scoreboard players operation #mod conf_s %= #y conf_s
scoreboard players set #sw1 conf_s 11
scoreboard players set #sw2 conf_s 29
scoreboard players operation #sw1 conf_s >< #sw2 conf_s
scoreboard players set #min conf_s 42
scoreboard players operation #min conf_s < #sw1 conf_s
scoreboard players set #max conf_s 5
scoreboard players operation #max conf_s > #sw2 conf_s

# Division by zero must leave dividend unchanged and report failure (success=0)
scoreboard players set #zero conf_s 0
scoreboard players set #dz conf_s 17
execute store success score #dz_ok conf_res run scoreboard players operation #dz conf_s /= #zero conf_s

# Reset & absent checks
scoreboard players set #tmp conf_s 99
scoreboard players reset #tmp conf_s
scoreboard players set #absent_hit conf_res 0
execute if score #tmp conf_s matches -1000..1000 run scoreboard players set #absent_hit conf_res 1

# 2. Switch-formation dispatch (8 cases)
scoreboard players set #sw_acc conf_res 0
scoreboard players set #k conf_s 0
function conf:switch_step
scoreboard players set #k conf_s 3
function conf:switch_step
scoreboard players set #k conf_s 6
function conf:switch_step
scoreboard players set #k conf_s 99
function conf:switch_step

# 3. Tail-recursive loop (25 iterations -> TailRecToLoop + LICM)
scoreboard players set #loop_i conf_loop 25
scoreboard players set #loop_acc conf_loop 0
scoreboard players set #loop_c1 conf_loop 3
scoreboard players set #loop_c2 conf_loop 7
function conf:tail_loop

# 4. Return / Return fail / Return run / Multi-target #tag Accumulator
execute store result score #ret_v1 conf_ret store success score #ret_s1 conf_ret run function conf:ret_val
execute store result score #ret_v2 conf_ret store success score #ret_s2 conf_ret run function conf:ret_fail
execute store result score #ret_v3 conf_ret store success score #ret_s3 conf_ret run function conf:ret_run_sub
execute store result score #tag_sum conf_ret store success score #tag_succ conf_ret run function #conf:multi_tag

# 5. Non-terminal If with empty function inside store (regression for Bug #2)
scoreboard players set #empty_guard conf_res 77
execute store success score #empty_guard conf_res if block 0 64 0 minecraft:stone run function conf:empty
