package dev.liberio.schemora.sample;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;

/** A monthly SIP (systematic investment plan) instruction. The table is created by Schemora, not Hibernate. */
@Entity
@Table(name = "sip_mandates")
public class SipMandate {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "investor_id", nullable = false)
    private Long investorId;

    @Column(name = "scheme_code", nullable = false)
    private String schemeCode;

    @Column(nullable = false)
    private BigDecimal amount;

    @Column(name = "sip_day", nullable = false)
    private Short sipDay;

    @Column(name = "step_up_percent")
    private BigDecimal stepUpPercent;

    protected SipMandate() {
    }

    public SipMandate(Long investorId, String schemeCode, BigDecimal amount, int sipDay) {
        this.investorId = investorId;
        this.schemeCode = schemeCode;
        this.amount = amount;
        this.sipDay = (short) sipDay;
        this.stepUpPercent = BigDecimal.ZERO;
    }

    public Long getId() {
        return id;
    }

    public String getSchemeCode() {
        return schemeCode;
    }

    public BigDecimal getAmount() {
        return amount;
    }
}
