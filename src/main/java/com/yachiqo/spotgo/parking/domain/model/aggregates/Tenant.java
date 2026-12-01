package com.yachiqo.spotgo.parking.domain.model.aggregates;
import jakarta.persistence.*;
import lombok.Getter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import com.yachiqo.spotgo.parking.domain.model.valueobjects.*;
import com.yachiqo.spotgo.billing.domain.model.aggregates.PaymentToken;
import java.time.Instant;
import java.net.URI;
import java.util.*;
import java.math.BigDecimal;
import static com.yachiqo.spotgo.parking.domain.model.valueobjects.ParkingValues.*;

@Entity @Table(name="tenants") @Getter
public class Tenant {
 private static final String BILLING_DETAILS = "billing_details";
 @Id @GeneratedValue(strategy=GenerationType.UUID) @Column(name="tenant_id", nullable=false, updatable=false) private UUID id;

 @Column(nullable=false) private String name;
 @Column(name="ruc", length=11) private String ruc;
 @Enumerated(EnumType.STRING) @Column(nullable=false) private TenantStatus status;
  @JdbcTypeCode(SqlTypes.JSON) @Column(name="coordinates",columnDefinition="jsonb",nullable=false) private Map<String,Object> coordinates;

 @Column(nullable=false) private String address;
 @Column(name="token_id") private UUID defaultPaymentTokenId;
 @ManyToOne(fetch=FetchType.LAZY)
 @JoinColumn(name="token_id",insertable=false,updatable=false,
  foreignKey=@ForeignKey(name="fk_tenants_default_payment_token"))
 private PaymentToken defaultPaymentToken;
  @JdbcTypeCode(SqlTypes.JSON) @Column(name="contact_data",columnDefinition="jsonb",nullable=false) private Map<String,Object> contactData;

  @JdbcTypeCode(SqlTypes.JSON) @Column(name="rules",columnDefinition="jsonb",nullable=false) private Map<String,Object> rules;

  @Column(name="created_at",nullable=false,updatable=false) private Instant createdAt;
 @Column(name="updated_at",nullable=false) private Instant updatedAt;
 @PrePersist void created() { createdAt=Instant.now(); updatedAt=createdAt; }
 @PreUpdate void updated() { updatedAt=Instant.now(); }

 protected Tenant() {}
 public Tenant(String name,String address,Map<String,Object> coordinates,Map<String,Object> contactData,Map<String,Object> rules) {
  this(name,address,coordinates,contactData,rules,null);
 }
 public Tenant(String name,String address,Map<String,Object> coordinates,Map<String,Object> contactData,Map<String,Object> rules,String ruc) {
  update(name,address,coordinates,contactData,rules,TenantStatus.ACTIVE);
  if (ruc != null && !ruc.matches("[0-9]{11}")) throw new IllegalArgumentException("RUC must contain 11 digits.");
  this.ruc = ruc;
 }
 public void update(String name,String address,Map<String,Object> coordinates,Map<String,Object> contactData,Map<String,Object> rules,TenantStatus status) {
  var updatedContactData = contactDetails(object(contactData));
  if (updatedContactData.containsKey("website")) {
   var website = URI.create((String) updatedContactData.get("website"));
   if (website.getHost() == null || website.getUserInfo() != null
       || !("https".equalsIgnoreCase(website.getScheme()) || "http".equalsIgnoreCase(website.getScheme()))) {
    throw new IllegalArgumentException("Website must be an HTTP or HTTPS URL.");
   }
  }
  if (this.contactData != null && this.contactData.containsKey(BILLING_DETAILS)) {
   updatedContactData.put(BILLING_DETAILS, this.contactData.get(BILLING_DETAILS));
  }
  this.name=text(name);this.address=text(address);this.coordinates=object(coordinates);this.contactData=updatedContactData;
  this.rules=object(rules);this.status=Objects.requireNonNull(status);
 }
 public void setDefaultPaymentTokenId(UUID tokenId){defaultPaymentTokenId=tokenId;}

 public void setBillingDetails(Map<String, Object> details) {
  var updatedContactData = new LinkedHashMap<>(contactData);
  updatedContactData.put(BILLING_DETAILS, Map.copyOf(details));
  contactData = updatedContactData;
 }

 public Map<String, Object> billingDetails() {
  var details = storedBillingDetails();
  details.remove("ruc");
  if (ruc != null) details.put("ruc", ruc);
  return details;
 }

 public void migrateLegacyBillingRuc() {
  var details = storedBillingDetails();
  if (!(details.get("ruc") instanceof String legacy) || !legacy.matches("[0-9]{11}")) return;
  if (ruc == null) ruc = legacy;
  details.remove("ruc");
  setBillingDetails(details);
 }

 private Map<String, Object> storedBillingDetails() {
  var result = new LinkedHashMap<String, Object>();
  if (contactData.get(BILLING_DETAILS) instanceof Map<?, ?> details) {
   details.forEach((key, value) -> { if (key instanceof String name && value != null) result.put(name, value); });
  }
  return result;
 }

 public Map<String, Object> publicContactData() {
  return contactDetails(contactData);
 }

 private static Map<String, Object> contactDetails(Map<String, Object> source) {
  var details = new LinkedHashMap<String, Object>();
  for (var key : List.of("email", "phone", "website")) {
   var item = source.get(key);
   if (item == null && key.equals("website")) item = source.get("web");
   if (item instanceof String value && !value.isBlank()) details.put(key, value.strip());
  }
  return details;
 }

}
