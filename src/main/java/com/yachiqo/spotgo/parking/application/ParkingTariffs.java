package com.yachiqo.spotgo.parking.application;
import java.math.*;
import java.time.*;
import java.util.*;
public final class ParkingTariffs {
 private static final ZoneId PARKING_TIME_ZONE=ZoneId.of("America/Lima");
 private ParkingTariffs() {}
 public static void validate(Map<String,Object> rules) {
  if(rules==null || !(rules.get("tariff_rules") instanceof Map<?,?> tariff)) throw new IllegalArgumentException("rules.tariff_rules is required.");
  positive(tariff.get("period_minutes"),"period_minutes");
  BigDecimal price=decimal(tariff.get("price_per_period"),"price_per_period");
  if(price.signum()<0 || price.scale()>2 || price.precision()>12) throw new IllegalArgumentException("Invalid price_per_period.");
  if(rules.containsKey("operating_hours")) {
   if(!(rules.get("operating_hours") instanceof Map<?,?> hours)) throw new IllegalArgumentException("Invalid operating hours.");
   int opens=minute(hours.get("opens_at_minutes"));
   int closes=minute(hours.get("closes_at_minutes"));
   if(opens>=closes) throw new IllegalArgumentException("Closing time must be after opening time.");
  }
  positive(rules.getOrDefault("lock_duration_minutes",10),"lock_duration_minutes");
  BigDecimal tolerance=decimal(rules.getOrDefault("overstay_tolerance_minutes",5),"overstay_tolerance_minutes");
  if(tolerance.signum()<0 || tolerance.stripTrailingZeros().scale()>0) throw new IllegalArgumentException("Invalid grace period.");
  if(rules.containsKey("allocation_rules") && (!(rules.get("allocation_rules") instanceof Map<?,?> m) || !m.isEmpty()))
   throw new IllegalArgumentException("allocation_rules does not support criteria yet; use {}.");
  if(rules.containsKey("coexistence_rules") && (!(rules.get("coexistence_rules") instanceof List<?> list) || list.stream().anyMatch(v -> !(v instanceof String s) || s.isBlank())))
   throw new IllegalArgumentException("coexistence_rules must be a list of strings.");
 }
 public static int lockMinutes(Map<String,Object> rules) { return positive(rules.getOrDefault("lock_duration_minutes",10),"lock_duration_minutes"); }
 public static long toleranceMinutes(Map<String,Object> rules) { return decimal(rules.getOrDefault("overstay_tolerance_minutes",5),"tolerancia").longValueExact(); }
 public static boolean isOpen(Map<String,Object> rules,Instant from,Instant to) {
  if(!(rules.get("operating_hours") instanceof Map<?,?> hours)) return true;
  int opens=minute(hours.get("opens_at_minutes"));
  int closes=minute(hours.get("closes_at_minutes"));
  if(opens==0 && closes==1439) return true;
  var day=from.atZone(PARKING_TIME_ZONE).toLocalDate().atStartOfDay(PARKING_TIME_ZONE);
  return !from.isBefore(day.plusMinutes(opens).toInstant()) && !to.isAfter(day.plusMinutes(closes).toInstant());
 }
 public static BigDecimal price(Map<String,Object> rules,Instant from,Instant to) {
  validate(rules);
  Map<?,?> tariff=(Map<?,?>)rules.get("tariff_rules");
  BigDecimal nanos=BigDecimal.valueOf(Duration.between(from,to).toNanos());
  BigDecimal unit=BigDecimal.valueOf(positive(tariff.get("period_minutes"),"period_minutes")).multiply(BigDecimal.valueOf(60000000000L));
  BigDecimal amount=nanos.multiply(decimal(tariff.get("price_per_period"),"price_per_period")).divide(unit,2,RoundingMode.HALF_UP);
  if(amount.precision()>12) throw new IllegalArgumentException("Amount is outside the DECIMAL(12,2) range.");
  return amount;
 }
 private static int minute(Object value) {
  try {
   int minute=decimal(value,"Operating minute").intValueExact();
   if(minute<0 || minute>=1440) throw new IllegalArgumentException("Operating minute is out of range.");
   return minute;
  } catch(ArithmeticException e) { throw new IllegalArgumentException("Operating minute must be an integer."); }
 }
 private static int positive(Object v,String name) {
  try {int n=decimal(v,name).intValueExact();if(n<=0 || n>525600) throw new IllegalArgumentException(name+" is out of range.");return n;}
  catch(ArithmeticException e){throw new IllegalArgumentException(name+" must be a positive integer.");}
 }
 private static BigDecimal decimal(Object v,String name) {
  try {return new BigDecimal(Objects.requireNonNull(v).toString());}
  catch(Exception e){throw new IllegalArgumentException(name+" must be numeric.");}
 }
}
