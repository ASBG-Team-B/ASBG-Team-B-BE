package com.ticketing.infra.dynamo;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import java.net.URI;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClientBuilder;

@Configuration
@ConditionalOnProperty(name = "ticketing.storage", havingValue = TicketingProperties.DYNAMODB)
public class DynamoDbConfig {

    @Bean
    public DynamoDbClient dynamoDbClient(TicketingProperties props) {
        DynamoDbClientBuilder builder = DynamoDbClient.builder()
                .region(Region.of(props.aws().region()));

        String endpoint = props.aws().dynamodbEndpoint();
        if (StringUtils.hasText(endpoint)) {
            // 로컬(DynamoDB Local): 아무 값이나 넣은 가짜 키로 접속. AWS 요금 없음
            builder.endpointOverride(URI.create(endpoint))
                    .credentialsProvider(StaticCredentialsProvider.create(
                            AwsBasicCredentials.create("local", "local")));
        } else {
            // 실제 AWS: ECS 태스크 역할(IAM Role) 등 기본 자격 증명 사용
            builder.credentialsProvider(DefaultCredentialsProvider.create());
        }
        return builder.build();
    }
}
