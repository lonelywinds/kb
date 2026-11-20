package com.kb;

import io.milvus.client.MilvusServiceClient;
import io.milvus.param.ConnectParam;

public class TmpMilvusConn {
    public static void main(String[] args) {
        for (String host : new String[]{"127.0.0.1", "localhost"}) {
            try {
                ConnectParam p = ConnectParam.newBuilder()
                        .withHost(host).withPort(19530)
                        .withConnectTimeout(8000L, java.util.concurrent.TimeUnit.MILLISECONDS)
                        .build();
                MilvusServiceClient c = new MilvusServiceClient(p);
                System.out.println(host + " OK, connected");
                c.close();
            } catch (Exception e) {
                System.out.println(host + " FAIL: " + e.getMessage());
            }
        }
    }
}
