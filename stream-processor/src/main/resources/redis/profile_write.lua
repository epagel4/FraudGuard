-- Materializa o perfil do stream no Redis de forma idempotente e versionada (ADR-0002).
-- O Redis fica fora da transação Kafka: um replay depois de falha reenvia perfis antigos, e a
-- versão (n, monotônico sob exactly-once) impede que eles sobrescrevam um mais novo.
-- KEYS[1] = {u:<customer>}:prof   KEYS[2] = {u:<customer>}:dev
-- ARGV: n, mean, m2, ttl_ms, device_1..device_k
local cur = tonumber(redis.call('HGET', KEYS[1], 'n') or '-1')
if tonumber(ARGV[1]) <= cur then
  return 0
end
redis.call('HSET', KEYS[1], 'n', ARGV[1], 'mean', ARGV[2], 'm2', ARGV[3])
redis.call('PEXPIRE', KEYS[1], ARGV[4])
redis.call('DEL', KEYS[2])
if #ARGV > 4 then
  redis.call('SADD', KEYS[2], unpack(ARGV, 5))
  redis.call('PEXPIRE', KEYS[2], ARGV[4])
end
return 1
