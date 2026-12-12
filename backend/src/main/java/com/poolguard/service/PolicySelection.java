package com.poolguard.service;

import com.poolguard.model.CheckPolicy;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

public final class PolicySelection {
    private PolicySelection() {}
    public static String scope(String value) {
        return value==null?"":String.join("\n",Arrays.stream(value.split("[,，\\s]+" )).filter(s -> !s.isBlank()).distinct().sorted().toList());
    }
    private static boolean matches(String scope,String value) {return scope==null || scope.isBlank() || Arrays.asList(scope.split("\n")).contains(value);}
    public static boolean applies(CheckPolicy p,String project,String model) {return matches(p.getProjectScope(),project) && matches(p.getModelScope(),model);}
    public static List<CheckPolicy> forModel(List<CheckPolicy> policies,String project,String model) {return policies.stream().filter(p -> applies(p,project,model)).toList();}
    public static String fingerprint(String model,List<CheckPolicy> policies) {
        try {
            var fields=new ArrayList<String>();fields.add(model);
            policies.stream().sorted(Comparator.comparing(p -> p.getId().toString())).forEach(p -> fields.addAll(List.of(
                p.getId().toString(),p.getTitle(),p.getExpectedAnswer(),p.getMatchMode().name(),scope(p.getProjectScope()),scope(p.getModelScope()),String.valueOf(p.isObserveOnly()),String.valueOf(p.getTolerance()))));
            var digest=MessageDigest.getInstance("SHA-256");
            for(var field:fields) {byte[] bytes=field.getBytes(StandardCharsets.UTF_8);digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());digest.update(bytes);}
            return HexFormat.of().formatHex(digest.digest());
        } catch(Exception e) {throw new IllegalStateException(e);}
    }
    /** Exact legacy hashes only: never carry evidence across a changed question set. */
    public static String legacyFingerprint(String model,List<CheckPolicy> policies,boolean alert) {
        try {
            var fields=new ArrayList<String>();fields.add(model);
            for(var p:policies) fields.addAll(List.of(p.getId().toString(),p.getVersion().toString(),p.getTitle(),p.getExpectedAnswer(),p.getMatchMode().name()));
            var digest=MessageDigest.getInstance("SHA-256");
            if(alert) return HexFormat.of().formatHex(digest.digest(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsBytes(fields)));
            for(var field:fields) {var bytes=field.getBytes(StandardCharsets.UTF_8);digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());digest.update(bytes);}
            return HexFormat.of().formatHex(digest.digest());
        } catch(Exception e) {throw new IllegalStateException(e);}
    }
}
