# Mini Redis

A small Redis-compatible in-memory database in plain Java 21, with no libraries. The real `redis-cli` can talk to it.

## Run it

    javac -d build src/*.java test/*.java
    java -cp build Server        # terminal 1
    java -cp build Client        # terminal 2, then try: SET name Asha
    java -cp build ServerTest    # run the tests

Data is saved in `data.aof` and reloaded on restart.

## What it supports

- Strings: `SET` (with `EX`, `PX`, `NX`, `XX`), `GET`, `INCR`, `DECR`, `INCRBY`
- Lists: `LPUSH`, `RPUSH`, `LPOP`, `RPOP`, `LLEN`, `LRANGE`
- Keys: `DEL`, `EXISTS`, `KEYS`, `TYPE`, `EXPIRE`, `TTL`, `PERSIST`

## How it works

1. `Server` accepts connections, one virtual thread per client.
2. `Protocol` reads and writes RESP, the language Redis clients speak.
3. `Store` runs each command inside one lock and appends every change to a log file. Replaying the log restores the data.

## Speed

`redis-benchmark`, 50,000 requests, 50 clients, same machine, both saving to a log file:

| | Mini Redis | Real Redis |
|---|---|---|
| SET per second | 36,900 | 103,100 |
| GET per second | 51,200 | 120,500 |

## Limits

- The log file grows forever (real Redis compacts it).
- A power cut can lose the last moments of writes, because it doesn't force each write to disk.
- No password, so it only accepts connections from the same computer.
