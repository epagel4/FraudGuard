-- Features do cartão em uma ida e volta, atômico (ADR-0002). Inclui a transação atual.
-- KEYS[1] = {c:<card>}:vel  ZSET  score = event_time_ms, member = "<tx_id>|<valor>"
-- KEYS[2] = {c:<card>}:loc  HASH  lat, lon, ts
-- KEYS[3] = {c:<card>}:flag STRING (alerta do assíncrono)
-- ARGV: now_ms, tx_id, amount, has_geo(0/1), lat, lon, max_window_ms, n, w_1..w_n (ms)
-- Retorno (strings): count_1, sum_1, ..., count_n, sum_n, km, minutes, speed_kmh, flagged
--   km/minutes/speed = "" quando desconhecidos (sem localização anterior ou sem geo)
local now = tonumber(ARGV[1])
local max_window = tonumber(ARGV[7])
local n = tonumber(ARGV[8])
local MAX_EVENTS = 1000  -- custo limitado por cartão, mesmo sob ataque

-- membro com tx_id: o retry da mesma transação não conta duas vezes
redis.call('ZADD', KEYS[1], now, ARGV[2] .. '|' .. ARGV[3])
redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', '(' .. (now - max_window))
if redis.call('ZCARD', KEYS[1]) > MAX_EVENTS then
  redis.call('ZREMRANGEBYRANK', KEYS[1], 0, -(MAX_EVENTS + 1))
end
redis.call('PEXPIRE', KEYS[1], max_window)

local out = {}
for i = 1, n do
  local members = redis.call('ZRANGEBYSCORE', KEYS[1], now - tonumber(ARGV[8 + i]), now)
  local sum = 0
  for _, m in ipairs(members) do
    sum = sum + tonumber(string.match(m, '|(.*)$'))
  end
  out[#out + 1] = tostring(#members)
  out[#out + 1] = tostring(sum)
end

local km, minutes, speed = '', '', ''
if ARGV[4] == '1' then
  local lat, lon = tonumber(ARGV[5]), tonumber(ARGV[6])
  local prev = redis.call('HMGET', KEYS[2], 'lat', 'lon', 'ts')
  if prev[3] then
    local plat, plon, pts = tonumber(prev[1]), tonumber(prev[2]), tonumber(prev[3])
    local r = math.pi / 180
    local a = math.sin((lat - plat) * r / 2) ^ 2
      + math.cos(plat * r) * math.cos(lat * r) * math.sin((lon - plon) * r / 2) ^ 2
    local d = 2 * 6371 * math.asin(math.min(1, math.sqrt(a)))
    local mins = math.abs(now - pts) / 60000
    km = string.format('%.3f', d)
    minutes = string.format('%.3f', mins)
    -- piso de 1 min: duas leituras quase simultâneas não viram velocidade infinita
    speed = string.format('%.3f', d / (math.max(mins, 1) / 60))
  end
  -- evento atrasado não sobrescreve uma posição mais nova
  if not prev[3] or now >= tonumber(prev[3]) then
    redis.call('HSET', KEYS[2], 'lat', ARGV[5], 'lon', ARGV[6], 'ts', ARGV[1])
    redis.call('PEXPIRE', KEYS[2], 2592000000)
  end
end
out[#out + 1] = km
out[#out + 1] = minutes
out[#out + 1] = speed
out[#out + 1] = tostring(redis.call('EXISTS', KEYS[3]))
return out
