package dev.jerry.allocationlens;
import java.nio.file.*;
import java.util.*;
public class LocalProbe {
 static volatile byte[] data;
 public static void main(String[] args) throws Exception {
  try (Capture c = new Capture()) {
   c.start();
   for(int i=0;i<160;i++){
    c.frame(System.nanoTime());
    for(int k=0;k<100;k++) data=new byte[16384];
    Thread.sleep(i%20==0?18:3);
   }
   c.finish();
   System.out.println(c.report(Path.of("build/probe"),Map.of("dev.jerry.allocationlens","probe")));
  }
  try(Capture c=new Capture()){ c.start(); c.finish();System.out.println(c.report(Path.of("build/probe"),Map.of())); }
 }
}
