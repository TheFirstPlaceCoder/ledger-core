package io.ledgercore.domain;

/** Supported ISO 4217 currencies and their minor-unit scales */
public enum Currency {
	/** US dollar */
	USD(2),
	/** Euro */
	EUR(2),
	/** Japanese yen */
	JPY(0),
	/** Kuwaiti dinar */
	KWD(3);

	private final int scale;

	Currency(int scale) {
		this.scale = scale;
	}

	/** Returns the number of minor-unit decimal places per major unit */
	public int scale() {
		return scale;
	}
}
