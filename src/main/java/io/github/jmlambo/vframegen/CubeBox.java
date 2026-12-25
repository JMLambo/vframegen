package io.github.jmlambo.vframegen;

/** A model's cube, asked for the box it really fills (ModelPartMixin). */
public interface CubeBox {
    /** min xyz, max xyz in model units. The cube's own min and max leave out how much it was made bigger (wool, a coat, armour). */
    float[] vframegen$box();
}
