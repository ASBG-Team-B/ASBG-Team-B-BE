package com.ticketing.stock;

import java.io.IOException;
import java.net.ServerSocket;

import com.amazonaws.services.dynamodbv2.local.main.ServerRunner;
import com.amazonaws.services.dynamodbv2.local.server.DynamoDBProxyServer;

import redis.embedded.RedisServer;

/**
 * 테스트용으로 PC 안에 DynamoDB Local 과 Redis 를 띄웁니다. (AWS 요금 0원, 테스트가 끝나면 사라짐)
 * 테스트 JVM 하나에서 한 번만 띄우고 같이 씁니다.
 */
final class LocalInfra {

    static final int DYNAMO_PORT = freePort();
    static final int REDIS_PORT = freePort();

    private static boolean started;

    private LocalInfra() {
    }

    static synchronized void start() {
        if (started) {
            return;
        }
        try {
            DynamoDBProxyServer dynamo = ServerRunner.createServerFromCommandLineArgs(
                    new String[] {"-inMemory", "-port", Integer.toString(DYNAMO_PORT)});
            dynamo.start();

            RedisServer redis = new RedisServer(REDIS_PORT);
            redis.start();

            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    redis.stop();
                    dynamo.stop();
                } catch (Exception ignored) {
                    // 테스트 종료 시점이라 무시
                }
            }));
            started = true;
        } catch (Exception e) {
            throw new IllegalStateException("로컬 DynamoDB/Redis 시작 실패", e);
        }
    }

    private static int freePort() {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
