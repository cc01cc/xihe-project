package com.cc01cc.p.xihe.cp.support;

import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import javax.sql.DataSource;

@org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods = false)
public class ReusableTestContextConfiguration {
    @org.springframework.context.annotation.Bean
    ReusableTestDatabaseRouting reusableTestDatabaseRouting() {
        return new ReusableTestDatabaseRouting();
    }
    @org.springframework.context.annotation.Bean
    @org.springframework.context.annotation.Primary
    DataSource reusedRoutingDataSource(ReusableTestDatabaseRouting routing) {
        return new LazyConnectionDataSourceProxy(routing);
    }
}
