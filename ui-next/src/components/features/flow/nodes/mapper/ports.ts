import { NodeData, PortData, PortSide } from "reaflow";
export const PORT_SOUTH = "SOUTH" as PortSide;
export const PORT_NORTH = "NORTH" as PortSide;

export type DiagramPort = PortData & { index?: number };

export const northPort = (
  node: NodeData,
  index?: number,
  hidden = false,
): DiagramPort => {
  const id = `${node.id}-north-port`;
  return {
    id,
    width: 2,
    height: 2,
    side: PORT_NORTH,
    disabled: true,
    hidden,
    index,
  };
};

/**
 * The index of the south port that is `position`th from the left, of `count`. ELK orders a node's
 * ports clockwise from its top-left corner, so along the bottom it counts from the right: branch 0
 * of a fork, or the first case of a switch, needs the highest index to be drawn leftmost.
 */
export const southPortIndexFromLeft = (position: number, count: number) =>
  count - 1 - position;

export const southPort = (node: NodeData, index?: number): DiagramPort => {
  const id = `${node.id}-south-port`;
  return {
    id,
    width: 2,
    height: 2,
    side: PORT_SOUTH,
    disabled: true,
    index,
  };
};
