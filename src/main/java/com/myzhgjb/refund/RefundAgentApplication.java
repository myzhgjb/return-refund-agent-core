package com.myzhgjb.refund;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 退货退款审批服务入口。
 */
@EnableScheduling
@SpringBootApplication
public class RefundAgentApplication {

    public static void main(String[] args) {
        SpringApplication.run(RefundAgentApplication.class, args);
    }
}
