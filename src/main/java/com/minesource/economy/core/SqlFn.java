package com.minesource.economy.core;

@FunctionalInterface
public interface SqlFn<T> {
    T apply(Tx tx) throws Exception;
}
